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

class RtCurrentVentusSharedMemoryHarness(params: RtMemoryUnitParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val rtRequest = Flipped(chisel3.util.Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = chisel3.util.Decoupled(new RtMemoryBackendResponse(params))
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

class RtCurrentVentusSharedMemoryPortHarness(params: RtMemoryUnitParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val logicalRequest = Flipped(chisel3.util.Decoupled(
      new RtMemReq128(params.core, params.destinationIndexBits)))
    val logicalResponse = chisel3.util.Decoupled(
      new RtMemRsp128(params.core, params.destinationIndexBits))
    val protocolFault = chisel3.util.Decoupled(new RtMemoryProtocolFault(params))
    val outstandingMask = Output(UInt(params.outstandingEntryCount.W))
  })

  private val port = Module(new RtCurrentVentusMemoryPort(params))
  private val memory = Module(new SharedMemory()(config))

  port.io.logicalRequest <> io.logicalRequest
  io.logicalResponse <> port.io.logicalResponse
  io.protocolFault <> port.io.protocolFault
  io.outstandingMask := port.io.outstandingMask
  port.io.sharedNormalRequest.valid := false.B
  port.io.sharedNormalRequest.bits := 0.U.asTypeOf(port.io.sharedNormalRequest.bits)
  port.io.sharedNormalResponse.ready := true.B
  port.io.globalNormalRequest.valid := false.B
  port.io.globalNormalRequest.bits := 0.U.asTypeOf(port.io.globalNormalRequest.bits)
  port.io.globalNormalResponse.ready := true.B
  port.io.globalRequest.ready := false.B
  port.io.globalResponse.valid := false.B
  port.io.globalResponse.bits := 0.U.asTypeOf(port.io.globalResponse.bits)

  memory.io.coreReq <> port.io.sharedRequest
  port.io.sharedResponse.valid := memory.io.coreRsp.valid
  port.io.sharedResponse.bits.instrId := memory.io.coreRsp.bits.instrId
  port.io.sharedResponse.bits.data := memory.io.coreRsp.bits.data
  port.io.sharedResponse.bits.activeMask := memory.io.coreRsp.bits.activeMask
  memory.io.coreRsp.ready := port.io.sharedResponse.ready
}

class RtCurrentVentusDCacheHarness(params: RtMemoryUnitParams) extends Module {
  private val config = (new MyConfig).toInstance
  val io = IO(new Bundle {
    val rtRequest = Flipped(chisel3.util.Decoupled(new RtMemoryBackendRequest(params)))
    val rtResponse = chisel3.util.Decoupled(new RtMemoryBackendResponse(params))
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
  private val params = RtMemoryUnitParams(
    RtCoreParams(requestEntryCount = 8, warpCount = 2, laneCount = 32,
      issueLanesPerBeat = 8, bankCount = 4, boundaryEntryCount = 2,
      forwardSlotCount = 2),
    outstandingEntryCount = 4,
    destinationIndexBits = 3
  )
  private def tag(id: Int): BigInt = (BigInt(1) << memory_requester_local_id_bits) | id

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

  private def initializeLogicalRequest(port: chisel3.util.DecoupledIO[RtMemoryBackendRequest]): Unit = {
    port.valid.poke(false.B)
    port.bits.accessKind.poke(RtMemAccessKind.Shared)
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
    port.bits.accessKind.poke(RtMemAccessKind.Shared)
    port.bits.operandRole.poke(RtMemOperandRole.RayState)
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


  "L1D maps a tagged RT line and holds a registered response under backpressure" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      val address = BigInt("12345680", 16)
      dut.io.rtRequest.bits.localTransactionId.poke(2.U)
      dut.io.rtRequest.bits.blockAddress.poke(address.U)
      dut.io.rtRequest.bits.fragmentValid.poke(10.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.rtRequest.ready.expect(false.B)
      dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.instrId.expect(tag(2).U)
      dut.io.memoryRequest.bits.tag.expect((address >> 12).U)
      dut.io.memoryRequest.bits.setIdx.expect(((address >> 7) & 31).U)
      for (lane <- 0 until 32) {
        dut.io.memoryRequest.bits.perLaneAddr(lane).activeMask.expect(
          ((lane >= 8 && lane < 16) || lane >= 24).B)
        dut.io.memoryRequest.bits.perLaneAddr(lane).blockOffset.expect(lane.U)
        dut.io.memoryRequest.bits.perLaneAddr(lane).wordOffset1H.expect(15.U)
      }
      dut.clock.step(2)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.clock.step()
      dut.io.rtRequest.valid.poke(false.B)
      dut.io.memoryResponse.bits.instrId.poke(tag(2).U)
      dut.io.memoryResponse.bits.data(8).poke("h11112222".U)
      dut.io.memoryResponse.bits.activeMask(8).poke(true.B)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.io.rtResponse.valid.expect(false.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(2.U)
      dut.io.rtResponse.bits.data.expect((BigInt("11112222", 16) << 256).U)
      dut.clock.step(3)
      dut.io.rtResponse.bits.localTransactionId.expect(2.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.rtResponse.valid.expect(false.B)
    }
  }

  "Shared packet formatting preserves natural bytes and fragmented masks" in {
    test(new RtCurrentVentusSharedMemoryAdapter(params)) { dut =>
      initializeShared(dut)
      dut.io.rtRequest.bits.localTransactionId.poke(3.U)
      dut.io.rtRequest.bits.blockAddress.poke("h70000180".U)
      dut.io.rtRequest.bits.isWrite.poke(true.B)
      dut.io.rtRequest.bits.fragmentValid.poke(5.U)
      dut.io.rtRequest.bits.data.poke(packedWords(i => BigInt("10000000", 16) + i).U)
      dut.io.rtRequest.bits.byteMask.poke(((BigInt(15) << 64) | 5).U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.memoryRequest.bits.instrId.expect(tag(3).U)
      dut.io.memoryRequest.bits.setIdx.expect(3.U)
      dut.io.memoryRequest.bits.isWrite.expect(true.B)
      dut.io.memoryRequest.bits.perLaneAddr(0).wordOffset1H.expect(5.U)
      dut.io.memoryRequest.bits.perLaneAddr(1).activeMask.expect(false.B)
      dut.io.memoryRequest.bits.perLaneAddr(16).activeMask.expect(true.B)
      dut.io.memoryRequest.bits.data(16).expect("h10000010".U)
    }
  }

  "L1D normalizes naturally positioned byte and halfword stores" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      dut.io.rtRequest.bits.localTransactionId.poke(1.U)
      dut.io.rtRequest.bits.blockAddress.poke("h18000000".U)
      dut.io.rtRequest.bits.isWrite.poke(true.B)
      dut.io.rtRequest.bits.fragmentValid.poke(1.U)
      dut.io.rtRequest.bits.byteMask.poke("h5c2".U)
      dut.io.rtRequest.bits.data.poke(packedWords {
        case 0 => BigInt("0000ab00", 16)
        case 1 => BigInt("cdef0000", 16)
        case 2 => BigInt("44332211", 16)
        case _ => BigInt(0)
      }.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.memoryRequest.bits.data(0).expect("hab".U)
      dut.io.memoryRequest.bits.data(1).expect("hcdef".U)
      dut.io.memoryRequest.bits.data(2).expect("h44332211".U)
    }
  }

  "the same local ID may be in flight for ordinary LSU and RT simultaneously" in {
    test(new RtCurrentVentusSharedMemoryAdapter(params)) { dut =>
      initializeShared(dut)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.io.normalResponse.ready.poke(true.B)
      dut.io.normalRequest.bits.instrId.poke(1.U)
      dut.io.normalRequest.valid.poke(true.B)
      dut.io.normalRequest.ready.expect(true.B)
      dut.clock.step()
      dut.io.normalRequest.valid.poke(false.B)
      // No LSU response has arrived. RT ID 1 must still issue immediately.
      dut.io.rtRequest.bits.localTransactionId.poke(1.U)
      dut.io.rtRequest.bits.blockAddress.poke("h70000200".U)
      dut.io.rtRequest.bits.fragmentValid.poke(1.U)
      dut.io.rtRequest.valid.poke(true.B)
      dut.io.rtRequest.ready.expect(true.B)
      dut.io.memoryRequest.bits.instrId.expect(tag(1).U)
      dut.clock.step()
      dut.io.rtRequest.valid.poke(false.B)
      dut.io.memoryResponse.bits.instrId.poke(tag(1).U)
      dut.io.memoryResponse.valid.poke(true.B)
      dut.io.normalResponse.valid.expect(false.B)
      dut.clock.step()
      // RT response is held while an ordinary response with the same ID passes.
      dut.io.memoryResponse.bits.instrId.poke(1.U)
      dut.io.normalResponse.valid.expect(true.B)
      dut.io.normalResponse.bits.instrId.expect(1.U)
      dut.io.rtResponse.valid.expect(true.B)
      dut.io.rtResponse.bits.localTransactionId.expect(1.U)
      dut.io.memoryResponse.ready.expect(true.B)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
      dut.io.rtResponse.valid.expect(false.B)
    }
  }

  "persistent LSU and RT sources both receive bounded fair grants" in {
    test(new RtCurrentVentusDCacheAdapter(params)) { dut =>
      initializeDCache(dut)
      dut.io.memoryRequest.ready.poke(true.B)
      dut.io.normalRequest.bits.instrId.poke(1.U)
      dut.io.normalRequest.valid.poke(true.B)
      dut.io.rtRequest.bits.localTransactionId.poke(2.U)
      dut.io.rtRequest.bits.blockAddress.poke("h20000000".U)
      dut.io.rtRequest.bits.fragmentValid.poke(1.U)
      dut.io.rtRequest.valid.poke(true.B)
      var ordinary = 0
      var rt = 0
      for (_ <- 0 until 8) {
        if (dut.io.normalRequest.ready.peek().litToBoolean) ordinary += 1
        if (dut.io.rtRequest.ready.peek().litToBoolean) rt += 1
        dut.clock.step()
      }
      assert(ordinary == 4 && rt == 4)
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
      dut.io.rtResponse.bits.data.expect(writeData.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
    }
  }

  "the production SharedMemory port preserves two buffered logical owners" in {
    test(new RtCurrentVentusSharedMemoryPortHarness(params)) { dut =>
      initializeOwnedLogicalRequest(dut.io.logicalRequest)
      dut.io.logicalResponse.ready.poke(false.B)
      dut.io.protocolFault.ready.poke(true.B)
      dut.clock.step()

      def enqueue(address: BigInt, owner: Int, destination: Int): Unit = {
        dut.io.logicalRequest.bits.blockAddress.poke(address.U)
        dut.io.logicalRequest.bits.isWrite.poke(false.B)
        dut.io.logicalRequest.bits.data.poke(0.U)
        dut.io.logicalRequest.bits.byteMask.poke(0.U)
        dut.io.logicalRequest.bits.fragmentValid.poke("hf".U)
        dut.io.logicalRequest.bits.destinationKind.poke(RtMemDestinationKind.Operand)
        dut.io.logicalRequest.bits.ownerRequestIndex.poke(owner.U)
        dut.io.logicalRequest.bits.destinationIndex.poke(destination.U)
        dut.io.logicalRequest.valid.poke(true.B)
        var wait = 0
        while (!dut.io.logicalRequest.ready.peek().litToBoolean && wait < 20) {
          dut.clock.step()
          wait += 1
        }
        assert(dut.io.logicalRequest.ready.peek().litToBoolean,
          s"logical request owner=$owner did not become ready")
        dut.clock.step()
        dut.io.logicalRequest.valid.poke(false.B)
      }

      enqueue(BigInt("70000400", 16), owner = 1, destination = 1)
      // Multiple RT owners may be in flight, including while responses stall.
      enqueue(BigInt("70000480", 16), owner = 2, destination = 0)

      var firstWait = 0
      while (!dut.io.logicalResponse.valid.peek().litToBoolean && firstWait < 30) {
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
        firstWait += 1
      }
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(1.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(1.U)
      dut.io.logicalResponse.bits.fragmentValid.expect("hf".U)

      dut.io.logicalResponse.ready.poke(true.B)
      dut.clock.step()
      var secondWait = 0
      while (!dut.io.logicalResponse.valid.peek().litToBoolean && secondWait < 30) {
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
        secondWait += 1
      }
      dut.io.logicalResponse.valid.expect(true.B)
      dut.io.logicalResponse.bits.ownerRequestIndex.expect(2.U)
      dut.io.logicalResponse.bits.destinationIndex.expect(0.U)
      dut.io.logicalResponse.bits.fragmentValid.expect("hf".U)
      dut.io.protocolFault.valid.expect(false.B)
      dut.clock.step()
      dut.io.outstandingMask.expect(0.U)
    }
  }

  "the adapter reads through the existing Ventus L1D miss and refill path" in {
    test(new RtCurrentVentusDCacheHarness(params)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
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
      var admissionWait = 0
      while (!dut.io.rtRequest.ready.peek().litToBoolean && admissionWait < 160) {
        dut.clock.step()
        admissionWait += 1
      }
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
      dut.io.rtResponse.bits.data.expect(packedWords { lane =>
        val active = lane < 8 || lane >= 16 && lane < 24
        if (active) BigInt("66000000", 16) + lane else BigInt(0)
      }.U)
      dut.io.rtResponse.ready.poke(true.B)
      dut.clock.step()
    }
  }


}
