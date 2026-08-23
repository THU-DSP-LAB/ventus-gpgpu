/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import L1Cache.{DCacheMemRsp, MyConfig}
import L1Cache.DCache.DataCachev2
import L1Cache.ShareMem.SharedMemory
import pipeline._
import rtcore._
import top.parameters._

class RtCurrentVentusSharedMemoryHarness(params: RtSharedLsuBoundaryParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val rtRequest = Flipped(chisel3.util.Decoupled(new RtSharedLsuRequest(params)))
    val rtResponse = chisel3.util.Decoupled(new RtSharedLsuResponse(params))
  })

  private val adapter = Module(new RtCurrentVentusSharedMemoryAdapter(params))
  private val memory = Module(new SharedMemory()(config))

  adapter.io.normalRequest.valid := false.B
  adapter.io.normalRequest.bits := 0.U.asTypeOf(adapter.io.normalRequest.bits)
  adapter.io.normalResponse.ready := true.B
  adapter.io.rtRequest <> io.rtRequest
  io.rtResponse <> adapter.io.rtResponse

  memory.io.coreReq.valid := adapter.io.memoryRequest.valid
  memory.io.coreReq.bits.instrId := adapter.io.memoryRequest.bits.instrId
  memory.io.coreReq.bits.isWrite := adapter.io.memoryRequest.bits.isWrite
  memory.io.coreReq.bits.setIdx := adapter.io.memoryRequest.bits.setIdx
  memory.io.coreReq.bits.perLaneAddr := adapter.io.memoryRequest.bits.perLaneAddr
  memory.io.coreReq.bits.data := adapter.io.memoryRequest.bits.data
  adapter.io.memoryRequest.ready := memory.io.coreReq.ready

  adapter.io.memoryResponse.valid := memory.io.coreRsp.valid
  adapter.io.memoryResponse.bits.instrId := memory.io.coreRsp.bits.instrId
  adapter.io.memoryResponse.bits.data := memory.io.coreRsp.bits.data
  adapter.io.memoryResponse.bits.activeMask := memory.io.coreRsp.bits.activeMask
  memory.io.coreRsp.ready := adapter.io.memoryResponse.ready
}

class RtCurrentVentusDCacheHarness(params: RtSharedLsuBoundaryParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val rtRequest = Flipped(chisel3.util.Decoupled(new RtSharedLsuRequest(params)))
    val rtResponse = chisel3.util.Decoupled(new RtSharedLsuResponse(params))
  })

  private val adapter = Module(new RtCurrentVentusDCacheAdapter(params))
  private val cache = Module(new DataCachev2(None)(config))
  private val lowerResponse = Module(new chisel3.util.Queue(new DCacheMemRsp()(config), 2))

  adapter.io.normalRequest.valid := false.B
  adapter.io.normalRequest.bits := 0.U.asTypeOf(adapter.io.normalRequest.bits)
  adapter.io.normalResponse.ready := true.B
  adapter.io.rtRequest <> io.rtRequest
  io.rtResponse <> adapter.io.rtResponse

  cache.io.coreReq <> adapter.io.memoryRequest
  adapter.io.memoryResponse.valid := cache.io.coreRsp.valid
  adapter.io.memoryResponse.bits.instrId := cache.io.coreRsp.bits.instrId
  adapter.io.memoryResponse.bits.data := cache.io.coreRsp.bits.data
  adapter.io.memoryResponse.bits.activeMask := cache.io.coreRsp.bits.activeMask
  cache.io.coreRsp.ready := adapter.io.memoryResponse.ready
  cache.io.perfEnable := false.B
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
  cache.io.memRsp <> lowerResponse.io.deq
}

class RtCurrentVentusMemoryAdapterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtSharedLsuBoundaryParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2, laneCount = 32,
      issueLanesPerBeat = 8, bankCount = 4, boundaryEntryCount = 2,
      forwardSlotCount = 2),
    outstandingEntryCount = 4,
    destinationIndexBits = 3
  )
  private val rtInstrId = lsu_nMshrEntry - 1

  private def packedWords(word: Int => BigInt): BigInt =
    (0 until 32).foldLeft(BigInt(0)) { case (packed, index) =>
      packed | ((word(index) & BigInt("ffffffff", 16)) << (index * 32))
    }

  private def initializeDCache(dut: RtCurrentVentusDCacheAdapter): Unit = {
    dut.io.normalRequest.valid.poke(false.B)
    dut.io.normalRequest.bits.instrId.poke(0.U)
    dut.io.normalRequest.bits.tag.poke(0.U)
    dut.io.normalRequest.bits.setIdx.poke(0.U)
    dut.io.normalRequest.bits.opcode.poke(0.U)
    dut.io.normalRequest.bits.param.poke(0.U)
    dut.io.normalRequest.bits.spike_info.foreach { info =>
      info.pc.poke(0.U)
      info.vaddr.poke(0.U)
    }
    for (lane <- 0 until num_thread) {
      dut.io.normalRequest.bits.perLaneAddr(lane).activeMask.poke(false.B)
      dut.io.normalRequest.bits.perLaneAddr(lane).blockOffset.poke(0.U)
      dut.io.normalRequest.bits.perLaneAddr(lane).wordOffset1H.poke(0.U)
      dut.io.normalRequest.bits.data(lane).poke(0.U)
    }
    initializeLogicalRequest(dut.io.rtRequest)
    dut.io.memoryRequest.ready.poke(false.B)
    initializeMemoryResponse(dut.io.memoryResponse)
    dut.io.normalResponse.ready.poke(false.B)
    dut.io.rtResponse.ready.poke(false.B)
  }

  private def initializeShared(dut: RtCurrentVentusSharedMemoryAdapter): Unit = {
    dut.io.normalRequest.valid.poke(false.B)
    dut.io.normalRequest.bits.instrId.poke(0.U)
    dut.io.normalRequest.bits.isWrite.poke(false.B)
    dut.io.normalRequest.bits.setIdx.poke(0.U)
    for (lane <- 0 until num_thread) {
      dut.io.normalRequest.bits.perLaneAddr(lane).activeMask.poke(false.B)
      dut.io.normalRequest.bits.perLaneAddr(lane).blockOffset.poke(0.U)
      dut.io.normalRequest.bits.perLaneAddr(lane).wordOffset1H.poke(0.U)
      dut.io.normalRequest.bits.data(lane).poke(0.U)
    }
    initializeLogicalRequest(dut.io.rtRequest)
    dut.io.memoryRequest.ready.poke(false.B)
    initializeMemoryResponse(dut.io.memoryResponse)
    dut.io.normalResponse.ready.poke(false.B)
    dut.io.rtResponse.ready.poke(false.B)
  }

  private def initializeLogicalRequest(port: chisel3.util.DecoupledIO[RtSharedLsuRequest]): Unit = {
    port.valid.poke(false.B)
    port.bits.localTransactionId.poke(0.U)
    port.bits.blockAddress.poke(0.U)
    port.bits.isWrite.poke(false.B)
    port.bits.data.poke(0.U)
    port.bits.byteMask.poke(0.U)
    port.bits.fragmentValid.poke(0.U)
  }

  private def initializeOwnedLogicalRequest(
    port: chisel3.util.DecoupledIO[RtMemReq128]
  ): Unit = {
    port.valid.poke(false.B)
    port.bits.blockAddress.poke(0.U)
    port.bits.isWrite.poke(false.B)
    port.bits.data.poke(0.U)
    port.bits.byteMask.poke(0.U)
    port.bits.fragmentValid.poke(0.U)
    port.bits.destinationKind.poke(0.U)
    port.bits.ownerRequestIndex.poke(0.U)
    port.bits.destinationIndex.poke(0.U)
  }

  private def initializeMemoryResponse(port: chisel3.util.DecoupledIO[DCacheCoreRsp_np]): Unit = {
    port.valid.poke(false.B)
    port.bits.instrId.poke(0.U)
    for (lane <- 0 until num_thread) {
      port.bits.data(lane).poke(0.U)
      port.bits.activeMask(lane).poke(false.B)
    }
  }

  private def enqueueDCacheRt(
    dut: RtCurrentVentusDCacheAdapter,
    address: BigInt,
    transactionId: Int,
    isWrite: Boolean,
    fragments: Int,
    data: BigInt = 0,
    byteMask: BigInt = 0
  ): Unit = {
    dut.io.rtRequest.bits.localTransactionId.poke(transactionId.U)
    dut.io.rtRequest.bits.blockAddress.poke(address.U)
    dut.io.rtRequest.bits.isWrite.poke(isWrite.B)
    dut.io.rtRequest.bits.data.poke(data.U)
    dut.io.rtRequest.bits.byteMask.poke(byteMask.U)
    dut.io.rtRequest.bits.fragmentValid.poke(fragments.U)
    dut.io.rtRequest.valid.poke(true.B)
    dut.io.rtRequest.ready.expect(true.B)
    dut.clock.step()
    dut.io.rtRequest.valid.poke(false.B)
  }

  private def enqueueSharedRt(
    dut: RtCurrentVentusSharedMemoryAdapter,
    address: BigInt,
    transactionId: Int,
    isWrite: Boolean,
    fragments: Int,
    data: BigInt = 0,
    byteMask: BigInt = 0
  ): Unit = {
    dut.io.rtRequest.bits.localTransactionId.poke(transactionId.U)
    dut.io.rtRequest.bits.blockAddress.poke(address.U)
    dut.io.rtRequest.bits.isWrite.poke(isWrite.B)
    dut.io.rtRequest.bits.data.poke(data.U)
    dut.io.rtRequest.bits.byteMask.poke(byteMask.U)
    dut.io.rtRequest.bits.fragmentValid.poke(fragments.U)
    dut.io.rtRequest.valid.poke(true.B)
    dut.io.rtRequest.ready.expect(true.B)
    dut.clock.step()
    dut.io.rtRequest.valid.poke(false.B)
  }

  "the current L1D adapter maps one RT line onto one native 32-lane request" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      dut.clock.step()

      val address = BigInt("12345680", 16)
      enqueueDCacheRt(dut, address, transactionId = 2,
        isWrite = false, fragments = 0xa)

      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.instrId.expect(rtInstrId.U)
      dut.io.memoryRequest.bits.opcode.expect(0.U)
      dut.io.memoryRequest.bits.param.expect(0.U)
      dut.io.memoryRequest.bits.tag.expect((address >> 12).U)
      dut.io.memoryRequest.bits.setIdx.expect(((address >> 7) & 0x1f).U)
      for (lane <- 0 until 32) {
        val expectedActive = lane >= 8 && lane < 16 || lane >= 24
        dut.io.memoryRequest.bits.perLaneAddr(lane).activeMask.expect(expectedActive.B)
        dut.io.memoryRequest.bits.perLaneAddr(lane).blockOffset.expect(lane.U)
        dut.io.memoryRequest.bits.perLaneAddr(lane).wordOffset1H.expect("hf".U)
      }

      dut.clock.step(2)
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.tag.expect((address >> 12).U)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.rtOwnsNativeId.expect(true.B)

      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.memoryResponse.bits.data(8).poke("h11112222".U)
      dut.io.memoryResponse.bits.data(31).poke("haabbccdd".U)
      dut.io.memoryResponse.bits.activeMask(8).poke(true.B)
      dut.io.memoryResponse.bits.activeMask(31).poke(true.B)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.normalResponse.valid.expect(false.B)
      dut.io.rtResponse.bits.localTransactionId.expect(2.U)
      dut.io.rtResponse.bits.fragmentValid.expect("ha".U)
      dut.io.rtResponse.bits.isWriteAck.expect(false.B)
      dut.io.rtResponse.bits.data.expect(packedWords { lane =>
        if (lane == 8) BigInt("11112222", 16)
        else if (lane == 31) BigInt("aabbccdd", 16)
        else BigInt(0)
      }.U)
      dut.clock.step(2)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.rtOwnsNativeId.expect(false.B)
    }
  }

  "the current SharedMemory adapter preserves fragment and byte masks" in {
    test(new RtCurrentVentusSharedMemoryAdapter(params)) { dut =>
      initializeShared(dut)
      dut.clock.step()

      val address = BigInt("70000180", 16)
      val data = packedWords(index => BigInt("10000000", 16) + index)
      val byteMask = (BigInt(5) << 0) | (BigInt(15) << (16 * 4))
      enqueueSharedRt(dut, address, transactionId = 3,
        isWrite = true, fragments = 0x5, data = data, byteMask = byteMask)

      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.instrId.expect(rtInstrId.U)
      dut.io.memoryRequest.bits.isWrite.expect(true.B)
      dut.io.memoryRequest.bits.setIdx.expect(3.U)
      dut.io.memoryRequest.bits.perLaneAddr(0).activeMask.expect(true.B)
      dut.io.memoryRequest.bits.perLaneAddr(0).wordOffset1H.expect(5.U)
      dut.io.memoryRequest.bits.data(0).expect("h10000000".U)
      dut.io.memoryRequest.bits.perLaneAddr(1).activeMask.expect(false.B)
      dut.io.memoryRequest.bits.perLaneAddr(8).activeMask.expect(false.B)
      dut.io.memoryRequest.bits.perLaneAddr(16).activeMask.expect(true.B)
      dut.io.memoryRequest.bits.perLaneAddr(16).wordOffset1H.expect("hf".U)
      dut.io.memoryRequest.bits.data(16).expect("h10000010".U)

      dut.io.memoryRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(3.U)
      dut.io.rtResponse.bits.fragmentValid.expect(5.U)
      dut.io.rtResponse.bits.isWriteAck.expect(true.B)
      dut.clock.step(2)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
    }
  }

  "the current L1D adapter normalizes naturally positioned masked-write data" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      dut.clock.step()

      val data = packedWords { lane =>
        lane match {
          case 0 => BigInt("0000ab00", 16)
          case 1 => BigInt("cdef0000", 16)
          case 2 => BigInt("44332211", 16)
          case _ => BigInt(0)
        }
      }
      val byteMask = (BigInt(2) << 0) | (BigInt(12) << 4) | (BigInt(5) << 8)
      enqueueDCacheRt(dut, BigInt("18000000", 16), transactionId = 1,
        isWrite = true, fragments = 1, data = data, byteMask = byteMask)

      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.opcode.expect(1.U)
      dut.io.memoryRequest.bits.perLaneAddr(0).wordOffset1H.expect(2.U)
      dut.io.memoryRequest.bits.data(0).expect("hab".U)
      dut.io.memoryRequest.bits.perLaneAddr(1).wordOffset1H.expect(12.U)
      dut.io.memoryRequest.bits.data(1).expect("hcdef".U)
      dut.io.memoryRequest.bits.perLaneAddr(2).wordOffset1H.expect(5.U)
      dut.io.memoryRequest.bits.data(2).expect("h44332211".U)
      dut.io.memoryRequest.bits.perLaneAddr(3).activeMask.expect(false.B)
    }
  }

  "native instrId ownership blocks only the colliding normal request" in {
    test(new RtCurrentVentusSharedMemoryAdapter(params)) { dut =>
      initializeShared(dut)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.io.normalResponse.ready.poke(true.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()

      dut.io.normalRequest.bits.instrId.poke(rtInstrId.U)
      dut.io.normalRequest.valid.poke(true.B)
      dut.io.normalRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.normalRequest.valid.poke(false.B)
      dut.io.normalOutstandingOnNativeId.expect(1.U)

      enqueueSharedRt(dut, BigInt("70000200", 16), transactionId = 1,
        isWrite = false, fragments = 1)
      dut.io.rtOwnsNativeId.expect(false.B)

      dut.io.normalRequest.bits.instrId.poke(2.U)
      dut.io.normalRequest.valid.poke(true.B)
      dut.io.normalRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.normalRequest.valid.poke(false.B)
      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.normalResponse.valid.expect(true.B)
      dut.io.rtResponse.valid.expect(false.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.normalOutstandingOnNativeId.expect(0.U)

      var waitCycles = 0
      while (!dut.io.rtOwnsNativeId.peek().litToBoolean && waitCycles < 4) {
        dut.clock.step()
        waitCycles += 1
      }
      dut.io.rtOwnsNativeId.expect(true.B)

      dut.io.normalRequest.bits.instrId.poke(rtInstrId.U)
      dut.io.normalRequest.valid.poke(true.B)
      dut.io.normalRequest.ready.expect(false.B)
      dut.io.normalRequest.bits.instrId.poke(3.U)
      dut.io.normalRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.normalRequest.valid.poke(false.B)

      dut.io.memoryResponse.bits.instrId.poke(3.U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.normalResponse.valid.expect(true.B)
      dut.io.rtResponse.valid.expect(false.B)
      dut.clock.step()
      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.normalResponse.valid.expect(false.B)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(1.U)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.rtOwnsNativeId.expect(false.B)
    }
  }

  "round-robin arbitration eventually accepts RT beside a persistent normal source" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.clock.step()
      enqueueDCacheRt(dut, BigInt("20000000", 16), transactionId = 3,
        isWrite = false, fragments = 1)

      dut.io.normalRequest.bits.instrId.poke(1.U)
      dut.io.normalRequest.valid.poke(true.B)
      var sawRt = false
      var accepted = 0
      while (!sawRt && accepted < 3) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          if (dut.io.memoryRequest.bits.instrId.peek().litValue == rtInstrId) sawRt = true
          accepted += 1
        }
        dut.clock.step()
      }
      assert(sawRt, "round-robin did not grant the eligible RT source")
      dut.io.normalRequest.valid.poke(false.B)

      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.io.rtResponse.valid.expect(true.B)
      dut.clock.step()
    }
  }

  "the adapter writes and reads through the existing Ventus SharedMemory RTL" in {
    test(new RtCurrentVentusSharedMemoryHarness(params)) { dut =>
      initializeLogicalRequest(dut.io.rtRequest)
      dut.io.rtResponse.ready.poke(false.B)
      dut.clock.step()

      val address = BigInt("70000300", 16)
      val writeData = packedWords { lane =>
        if (lane < 8) BigInt("5a000000", 16) + lane else BigInt(0)
      }
      dut.io.rtRequest.bits.localTransactionId.poke(1.U)
      dut.io.rtRequest.bits.blockAddress.poke(address.U)
      dut.io.rtRequest.bits.isWrite.poke(true.B)
      dut.io.rtRequest.bits.data.poke(writeData.U)
      dut.io.rtRequest.bits.byteMask.poke(BigInt("ffffffff", 16).U)
      dut.io.rtRequest.bits.fragmentValid.poke(1.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.rtRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.rtRequest.valid.poke(false.B)

      var writeWait = 0
      while (!dut.io.rtResponse.valid.peek().litToBoolean && writeWait < 20) {
        dut.clock.step()
        writeWait += 1
      }
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(1.U)
      dut.io.rtResponse.bits.isWriteAck.expect(true.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.rtResponse.ready.poke(false.B)

      dut.io.rtRequest.bits.localTransactionId.poke(2.U)
      dut.io.rtRequest.bits.blockAddress.poke(address.U)
      dut.io.rtRequest.bits.isWrite.poke(false.B)
      dut.io.rtRequest.bits.data.poke(0.U)
      dut.io.rtRequest.bits.byteMask.poke(0.U)
      dut.io.rtRequest.bits.fragmentValid.poke(1.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.rtRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.rtRequest.valid.poke(false.B)

      var readWait = 0
      while (!dut.io.rtResponse.valid.peek().litToBoolean && readWait < 20) {
        dut.clock.step()
        readWait += 1
      }
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(2.U)
      dut.io.rtResponse.bits.isWriteAck.expect(false.B)
      dut.io.rtResponse.bits.fragmentValid.expect(1.U)
      dut.io.rtResponse.bits.data.expect(writeData.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
    }
  }

  "the adapter reads through the existing Ventus L1D miss and refill path" in {
    test(new RtCurrentVentusDCacheHarness(params)) { dut =>
      initializeLogicalRequest(dut.io.rtRequest)
      dut.io.rtResponse.ready.poke(false.B)
      dut.clock.step()

      dut.io.rtRequest.bits.localTransactionId.poke(3.U)
      dut.io.rtRequest.bits.blockAddress.poke(BigInt("24000180", 16).U)
      dut.io.rtRequest.bits.isWrite.poke(false.B)
      dut.io.rtRequest.bits.data.poke(0.U)
      dut.io.rtRequest.bits.byteMask.poke(0.U)
      dut.io.rtRequest.bits.fragmentValid.poke(5.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.rtRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.rtRequest.valid.poke(false.B)

      var waitCycles = 0
      while (!dut.io.rtResponse.valid.peek().litToBoolean && waitCycles < 100) {
        dut.clock.step()
        waitCycles += 1
      }
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(3.U)
      dut.io.rtResponse.bits.fragmentValid.expect(5.U)
      dut.io.rtResponse.bits.data.expect(packedWords { lane =>
        val active = lane < 8 || lane >= 16 && lane < 24
        if (active) BigInt("66000000", 16) + lane else BigInt(0)
      }.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
    }
  }

  "the production port restores logical owner and destination outside LSU MSHRv2" in {
    test(new RtCurrentVentusSharedMemoryPort(params)) { dut =>
      initializeOwnedLogicalRequest(dut.io.logicalRequest)
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.protocolFault.ready.poke(true.B)
      dut.io.normalRequest.valid.poke(false.B)
      dut.io.normalRequest.bits.instrId.poke(0.U)
      dut.io.normalRequest.bits.isWrite.poke(false.B)
      dut.io.normalRequest.bits.setIdx.poke(0.U)
      for (lane <- 0 until num_thread) {
        dut.io.normalRequest.bits.perLaneAddr(lane).activeMask.poke(false.B)
        dut.io.normalRequest.bits.perLaneAddr(lane).blockOffset.poke(0.U)
        dut.io.normalRequest.bits.perLaneAddr(lane).wordOffset1H.poke(0.U)
        dut.io.normalRequest.bits.data(lane).poke(0.U)
      }
      dut.io.normalResponse.ready.poke(true.B)
      dut.io.memoryRequest.ready.poke(true.B)
      initializeMemoryResponse(dut.io.memoryResponse)
      dut.clock.step()

      dut.io.logicalRequest.bits.blockAddress.poke(BigInt("70000400", 16).U)
      dut.io.logicalRequest.bits.isWrite.poke(false.B)
      dut.io.logicalRequest.bits.fragmentValid.poke(1.U)
      dut.io.logicalRequest.bits.destinationKind.poke(RtMemDestinationKind.Boundary)
      dut.io.logicalRequest.bits.ownerRequestIndex.poke(6.U)
      dut.io.logicalRequest.bits.destinationIndex.poke(4.U)
      dut.io.logicalRequest.valid.poke(true.B)
      dut.io.logicalRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.logicalRequest.valid.poke(false.B)

      var requestWait = 0
      while (!dut.io.memoryRequest.valid.peek().litToBoolean && requestWait < 10) {
        dut.clock.step()
        requestWait += 1
      }
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.instrId.expect(rtInstrId.U)
      dut.clock.step()

      dut.io.memoryResponse.bits.instrId.poke(rtInstrId.U)
      dut.io.memoryResponse.bits.data(0).poke("hcafef00d".U)
      dut.io.memoryResponse.bits.activeMask(0).poke(true.B)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

      var responseWait = 0
      while (!dut.io.logicalResponse.valid.peek().litToBoolean && responseWait < 10) {
        dut.clock.step()
        responseWait += 1
      }
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.destinationKind.expect(RtMemDestinationKind.Boundary)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(6.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(4.U)
      dut.io.logicalResponse.bits.fragmentValid.expect(1.U)
      assert((dut.io.logicalResponse.bits.data.peek().litValue & BigInt("ffffffff", 16)) ===
        BigInt("cafef00d", 16))
      dut.io.protocolFault.valid.expect(false.B)
      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.outstandingMask.expect(0.U)
    }
  }
}
