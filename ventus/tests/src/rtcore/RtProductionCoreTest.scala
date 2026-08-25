/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtProductionCoreTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 4,
    warpCount = 2,
    laneCount = 2,
    issueLanesPerBeat = 1,
    bankCount = 4,
    boundaryEntryCount = 2,
    forwardSlotCount = 2
  )
  private val schedulers = RtTargetSchedulerSetParams(params, 1, 1, 1, 1)

  private def fp(value: Float): BigInt =
    BigInt(java.lang.Float.floatToRawIntBits(value) & 0xffffffffL)

  private def word(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffff", 16)) << (offset * 8))
  }

  private def dword(line: BigInt, offset: Int, value: BigInt): BigInt = {
    val mask = BigInt("ffffffffffffffff", 16) << (offset * 8)
    (line & ~mask) | ((value & BigInt("ffffffffffffffff", 16)) << (offset * 8))
  }

  private def initialize(dut: RtProductionCore): Unit = {
    dut.io.issueHeader.valid.poke(false.B)
    dut.io.issueHeader.bits.operation.poke(0.U)
    dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
    dut.io.issueHeader.bits.destinationVreg.poke(0.U)
    dut.io.issueHeader.bits.issuePc.poke(0.U)
    dut.io.issueHeader.bits.activeLaneMask.poke(0.U)
    dut.io.issueLaneBeat.valid.poke(false.B)
    dut.io.issueLaneBeat.bits.addressKind.poke(0.U)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(0.U)
    dut.io.issueLaneBeat.bits.address(0).poke(0.U)
    for (warp <- 0 until params.warpCount) {
      dut.io.fenceReady(warp).poke(true.B)
      dut.io.placementValid(warp).poke((warp == 0).B)
      dut.io.privateRegionBase(warp).poke((if (warp == 0) 0x1000 else 0).U)
      dut.io.privateRegionLimit(warp).poke((if (warp == 0) 0x2000 else 0).U)
      dut.io.ownersQuiescent(warp).poke(true.B)
    }
    dut.io.privateRequest.ready.poke(true.B)
    dut.io.globalRequest.ready.poke(true.B)
    dut.io.privateResponse.valid.poke(false.B)
    dut.io.privateResponse.bits.data.poke(0.U)
    dut.io.privateResponse.bits.accessFault.poke(false.B)
    dut.io.privateResponse.bits.isWriteAck.poke(false.B)
    dut.io.privateResponse.bits.fragmentValid.poke(0.U)
    dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
    dut.io.privateResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.privateResponse.bits.destinationIndex.poke(0.U)
    dut.io.globalResponse.valid.poke(false.B)
    dut.io.globalResponse.bits.data.poke(0.U)
    dut.io.globalResponse.bits.accessFault.poke(false.B)
    dut.io.globalResponse.bits.isWriteAck.poke(false.B)
    dut.io.globalResponse.bits.fragmentValid.poke(0.U)
    dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
    dut.io.globalResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.globalResponse.bits.destinationIndex.poke(0.U)
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.releaseCompletion.ready.poke(true.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def sendBeat(
    dut: RtProductionCore,
    kind: UInt,
    address: BigInt
  ): Unit = {
    dut.io.issueLaneBeat.bits.addressKind.poke(kind)
    dut.io.issueLaneBeat.bits.beatIndex.poke(0.U)
    dut.io.issueLaneBeat.bits.laneValid.poke(1.U)
    dut.io.issueLaneBeat.bits.address(0).poke(address.U)
    dut.io.issueLaneBeat.valid.poke(true.B)
    dut.io.issueLaneBeat.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueLaneBeat.valid.poke(false.B)
  }

  private def waitFor(valid: Bool, clock: Clock, limit: Int): Unit = {
    var cycles = 0
    while (!valid.peek().litToBoolean && cycles < limit) {
      clock.step()
      cycles += 1
    }
    assert(valid.peek().litToBoolean, s"production RtCore timed out after $limit cycles")
  }

  private case class ServicedRequest(
    privatePort: Boolean,
    write: Boolean,
    blockAddress: BigInt,
    destinationKind: BigInt,
    owner: BigInt,
    fragmentValid: BigInt
  )

  private def applyWrite(oldLine: BigInt, data: BigInt, byteMask: BigInt): BigInt = {
    var next = oldLine
    for (byte <- 0 until 128 if ((byteMask >> byte) & 1) != 0) {
      val mask = BigInt(0xff) << (byte * 8)
      next = (next & ~mask) | (data & mask)
    }
    next
  }

  /** Services exactly one accepted current-port RT memory packet.  Requests
    * remain backpressured until their fields have been sampled, so the model
    * cannot accidentally lose a packet while advancing the clock. */
  private def serviceOne(
    dut: RtProductionCore,
    privateMemory: collection.mutable.Map[BigInt, BigInt],
    globalMemory: collection.mutable.Map[BigInt, BigInt],
    idleLimit: Int = 800
  ): ServicedRequest = {
    dut.io.privateRequest.ready.poke(false.B)
    dut.io.globalRequest.ready.poke(false.B)
    var idle = 0
    while (!dut.io.privateRequest.valid.peek().litToBoolean &&
      !dut.io.globalRequest.valid.peek().litToBoolean && idle < idleLimit) {
      dut.io.protocolFault.valid.expect(false.B)
      dut.clock.step()
      idle += 1
    }
    assert(idle < idleLimit, s"no RT memory request appeared within $idleLimit cycles")

    val privatePort = dut.io.privateRequest.valid.peek().litToBoolean
    val request = if (privatePort) dut.io.privateRequest else dut.io.globalRequest
    val response = if (privatePort) dut.io.privateResponse else dut.io.globalResponse
    val memory = if (privatePort) privateMemory else globalMemory
    val block = request.bits.blockAddress.peek().litValue
    val isWrite = request.bits.isWrite.peek().litToBoolean
    val data = request.bits.data.peek().litValue
    val byteMask = request.bits.byteMask.peek().litValue
    val fragments = request.bits.fragmentValid.peek().litValue
    val destination = request.bits.destinationKind.peek().litValue
    val owner = request.bits.ownerRequestIndex.peek().litValue
    val destinationIndex = request.bits.destinationIndex.peek().litValue
    val oldLine = memory.getOrElse(block, BigInt(0))
    if (privatePort) dut.io.privateRequest.ready.poke(true.B)
    else dut.io.globalRequest.ready.poke(true.B)
    dut.clock.step()
    dut.io.privateRequest.ready.poke(false.B)
    dut.io.globalRequest.ready.poke(false.B)

    if (isWrite) {
      memory(block) = applyWrite(oldLine, data, byteMask)
    }
    response.bits.data.poke((if (isWrite) BigInt(0) else oldLine).U)
    response.bits.accessFault.poke(false.B)
    response.bits.isWriteAck.poke(isWrite.B)
    response.bits.fragmentValid.poke(fragments.U)
    response.bits.destinationKind.poke(destination.U)
    response.bits.ownerRequestIndex.poke(owner.U)
    response.bits.destinationIndex.poke(destinationIndex.U)
    response.valid.poke(true.B)
    var responseCycles = 0
    while (!response.ready.peek().litToBoolean && responseCycles < 80) {
      dut.clock.step()
      responseCycles += 1
    }
    assert(response.ready.peek().litToBoolean,
      s"RT response was not accepted: private=$privatePort write=$isWrite " +
        s"block=0x${block.toString(16)} destination=$destination " +
        s"owner=$owner fragments=0x${fragments.toString(16)} " +
        s"destinationIndex=$destinationIndex protocolFault=" +
        dut.io.protocolFault.valid.peek().litToBoolean)
    dut.clock.step()
    response.valid.poke(false.B)

    ServicedRequest(privatePort, isWrite, block, destination, owner, fragments)
  }

  private def loadWord(memory: collection.mutable.Map[BigInt, BigInt], address: BigInt): BigInt = {
    val block = address & ~BigInt(0x7f)
    val offset = (address - block).toInt
    (memory.getOrElse(block, BigInt(0)) >> (offset * 8)) & BigInt("ffffffff", 16)
  }

  private def loadDword(memory: collection.mutable.Map[BigInt, BigInt], address: BigInt): BigInt =
    loadWord(memory, address) | (loadWord(memory, address + 4) << 32)

  private def storeWord(memory: collection.mutable.Map[BigInt, BigInt],
                        address: BigInt, value: BigInt): Unit = {
    val block = address & ~BigInt(0x7f)
    val offset = (address - block).toInt
    memory(block) = word(memory.getOrElse(block, BigInt(0)), offset, value)
  }

  "one real Node miss preserves its owner from hard-op issue to terminal writeback" in {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.clock.step()

      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(3.U)
      dut.io.issueHeader.bits.issuePc.poke("h100".U)
      dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)

      sendBeat(dut, RtIssueAddressKind.Pds, BigInt("2000", 16))
      sendBeat(dut, RtIssueAddressKind.Private, BigInt("1000", 16))

      var privateLine = BigInt("81", 16)
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(10.0f))
      privateLine = dword(privateLine, 0x58, BigInt("80000000", 16))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x4c + axis * 4, fp(1.0f))
      }

      // Fresh admission first classifies the canonical root through Frontier
      // Control; the following Node pass then acquires its full private mask.
      waitFor(dut.io.privateRequest.valid, dut.clock, 80)
      dut.io.privateRequest.bits.isWrite.expect(false.B)
      dut.io.privateRequest.bits.blockAddress.expect("h1000".U)
      dut.io.privateRequest.bits.fragmentValid.expect("b0011".U)
      dut.io.privateRequest.bits.destinationKind.expect(RtMemDestinationKind.Operand)
      val owner = dut.io.privateRequest.bits.ownerRequestIndex.peek().litValue
      val frontierSlot = dut.io.privateRequest.bits.destinationIndex.peek().litValue
      dut.clock.step()
      dut.io.privateResponse.bits.data.poke(privateLine.U)
      dut.io.privateResponse.bits.accessFault.poke(false.B)
      dut.io.privateResponse.bits.isWriteAck.poke(false.B)
      dut.io.privateResponse.bits.fragmentValid.poke("b0011".U)
      dut.io.privateResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.privateResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.privateResponse.bits.destinationIndex.poke(frontierSlot.U)
      dut.io.privateResponse.valid.poke(true.B)
      waitFor(dut.io.privateResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.privateResponse.valid.poke(false.B)

      waitFor(dut.io.privateRequest.valid, dut.clock, 80)
      dut.io.privateRequest.bits.isWrite.expect(false.B)
      dut.io.privateRequest.bits.blockAddress.expect("h1000".U)
      dut.io.privateRequest.bits.fragmentValid.expect("b0111".U)
      dut.io.privateRequest.bits.ownerRequestIndex.expect(owner.U)
      val slot = dut.io.privateRequest.bits.destinationIndex.peek().litValue
      dut.clock.step()
      dut.io.privateResponse.bits.data.poke(privateLine.U)
      dut.io.privateResponse.bits.fragmentValid.poke("b0111".U)
      dut.io.privateResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.privateResponse.bits.destinationIndex.poke(slot.U)
      dut.io.privateResponse.valid.poke(true.B)
      waitFor(dut.io.privateResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.privateResponse.valid.poke(false.B)

      waitFor(dut.io.globalRequest.valid, dut.clock, 80)
      dut.io.globalRequest.bits.isWrite.expect(false.B)
      dut.io.globalRequest.bits.blockAddress.expect("h80000080".U)
      dut.io.globalRequest.bits.fragmentValid.expect("b1111".U)
      dut.io.globalRequest.bits.ownerRequestIndex.expect(owner.U)
      dut.io.globalRequest.bits.destinationIndex.expect(slot.U)
      dut.clock.step()

      var emptyBox = BigInt(0)
      for (child <- 0 until 4) {
        emptyBox = word(emptyBox, child * 4, BigInt("ffffffff", 16))
      }
      emptyBox = word(emptyBox, 0x70, BigInt("ffffffff", 16))
      emptyBox |= BigInt("ff", 16) << (0x74 * 8)
      emptyBox |= BigInt(1) << (0x75 * 8)
      dut.io.globalResponse.bits.data.poke(emptyBox.U)
      dut.io.globalResponse.bits.accessFault.poke(false.B)
      dut.io.globalResponse.bits.isWriteAck.poke(false.B)
      dut.io.globalResponse.bits.fragmentValid.poke("b1111".U)
      dut.io.globalResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.globalResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.globalResponse.bits.destinationIndex.poke(slot.U)
      dut.io.globalResponse.valid.poke(true.B)
      waitFor(dut.io.globalResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.globalResponse.valid.poke(false.B)

      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 300) {
        if (dut.io.privateRequest.valid.peek().litToBoolean) {
          dut.io.privateRequest.bits.isWrite.expect(false.B)
        }
        if (dut.io.globalRequest.valid.peek().litToBoolean) {
          dut.io.globalRequest.bits.isWrite.expect(false.B)
        }
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
        cycles += 1
      }
      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        "production RtCore did not produce terminal writeback")
      dut.io.traverseWriteback.bits.hardwareWarpId.expect(0.U)
      dut.io.traverseWriteback.bits.destinationVreg.expect(3.U)
      dut.io.traverseWriteback.bits.writeMask.expect(1.U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.MissReason))
      dut.io.traverseWriteback.bits.issuePc.expect("h100".U)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect(1.U)
    }
  }

  "Spike V5 TLAS-BLAS triangle fixture reaches an any-hit boundary with matching S3-S5 facts" in {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.privateRequest.ready.poke(false.B)
      dut.io.globalRequest.ready.poke(false.B)
      dut.clock.step()

      val privateMemory = collection.mutable.Map.empty[BigInt, BigInt]
      val globalMemory = collection.mutable.Map.empty[BigInt, BigInt]
      val privateAddress = BigInt("1000", 16)
      val pdsAddress = BigInt("2000", 16)
      val tlas = BigInt("80000000", 16)
      val blas = BigInt("81000000", 16)

      var privateLine = BigInt("81", 16) // TLAS Box4 root in frontier slot 0
      privateLine = word(privateLine, 0x30, fp(0.0f))
      privateLine = word(privateLine, 0x34, fp(100.0f))
      privateLine = word(privateLine, 0x38, 0)
      privateLine = word(privateLine, 0x3c,
        BigInt("ff", 16) | (BigInt(1) << 14) | (BigInt(1) << 15))
      for (axis <- 0 until 3) {
        privateLine = word(privateLine, 0x40 + axis * 4, fp(0.0f))
        privateLine = word(privateLine, 0x4c + axis * 4,
          if (axis < 2) BigInt("7f7fffff", 16) else fp(1.0f))
        privateLine = word(privateLine, 0x60 + axis * 4,
          if (axis < 2) fp(0.0f) else fp(1.0f))
      }
      privateLine = dword(privateLine, 0x58, tlas)
      privateMemory(privateAddress) = privateLine

      var rootBox = BigInt(0)
      rootBox = word(rootBox, 0x00, BigInt("103", 16))
      for (child <- 1 until 4) {
        rootBox = word(rootBox, child * 4, BigInt("ffffffff", 16))
      }
      Seq(-1.0f, -1.0f, 1.0f).zipWithIndex.foreach { case (value, axis) =>
        rootBox = word(rootBox, 0x10 + axis * 0x10, fp(value))
      }
      Seq(1.0f, 1.0f, 9.0f).zipWithIndex.foreach { case (value, axis) =>
        rootBox = word(rootBox, 0x40 + axis * 0x10, fp(value))
      }
      rootBox = word(rootBox, 0x70, BigInt("ffffffff", 16))
      rootBox |= BigInt("ff", 16) << (0x74 * 8)
      rootBox |= BigInt(1) << (0x75 * 8)
      globalMemory(tlas + 0x80) = rootBox

      var instance = BigInt(0)
      instance = dword(instance, 0x00, blas)
      instance = word(instance, 0x08, 0)
      instance = word(instance, 0x0c, BigInt("ff", 16))
      instance = word(instance, 0x10, 4)
      instance = word(instance, 0x14, 0)
      instance = word(instance, 0x18, 55)
      instance = word(instance, 0x1c, BigInt("80", 16))
      val identity = Seq(
        1.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 1.0f, 0.0f)
      identity.zipWithIndex.foreach { case (value, element) =>
        instance = word(instance, 0x20 + element * 4, fp(value))
        instance = word(instance, 0x50 + element * 4, fp(value))
      }
      globalMemory(tlas + 0x100) = instance

      var blasHeader = BigInt(0)
      blasHeader = word(blasHeader, 0x00, BigInt("53415456", 16))
      blasHeader = word(blasHeader, 0x04, BigInt("00500002", 16))
      blasHeader = word(blasHeader, 0x08, 1)
      blasHeader = word(blasHeader, 0x10, BigInt("82", 16))
      blasHeader = word(blasHeader, 0x14, 1)
      blasHeader = word(blasHeader, 0x18, BigInt("50", 16))
      blasHeader = word(blasHeader, 0x1c, BigInt("70", 16))
      globalMemory(blas) = blasHeader

      var triangle = BigInt(0)
      val vertices = Seq(
        Seq(-1.0f, -1.0f, 5.0f),
        Seq(1.0f, -1.0f, 5.0f),
        Seq(0.0f, 1.0f, 5.0f))
      for (vertex <- vertices.indices; axis <- 0 until 3) {
        triangle = word(triangle, vertex * 0x0c + axis * 4,
          fp(vertices(vertex)(axis)))
      }
      triangle = word(triangle, 0x24, 188)
      triangle = word(triangle, 0x28, 5)
      triangle = word(triangle, 0x2c, 2)
      triangle = word(triangle, 0x30, 0) // non-opaque
      triangle = word(triangle, 0x34, 55)
      triangle = dword(triangle, 0x38, blas + 0x80)
      globalMemory(blas + 0x80) = triangle

      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(7.U)
      dut.io.issueHeader.bits.issuePc.poke("h180".U)
      dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, pdsAddress)
      sendBeat(dut, RtIssueAddressKind.Private, privateAddress)

      val serviced = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 500) {
        if (dut.io.privateRequest.valid.peek().litToBoolean ||
          dut.io.globalRequest.valid.peek().litToBoolean) {
          serviced += serviceOne(dut, privateMemory, globalMemory)
        } else {
          assert(!dut.io.protocolFault.valid.peek().litToBoolean,
            s"unexpected protocol fault cause=0x${dut.io.protocolFault.bits.cause.peek().litValue.toString(16)} " +
              s"after serviced=${serviced.mkString("[", ", ", "]")}")
          dut.clock.step()
        }
        cycles += 1
      }
      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        "production RtCore did not reach the Spike any-hit boundary; " +
          s"serviced=${serviced.mkString("[", ", ", "]")} " +
          s"residentState=${dut.io.resident(0).state.peek().litValue} " +
          s"currentTraverse=${dut.io.resident(0).currentTraverseValid.peek().litToBoolean}")
      dut.io.traverseWriteback.bits.hardwareWarpId.expect(0.U)
      dut.io.traverseWriteback.bits.destinationVreg.expect(7.U)
      dut.io.traverseWriteback.bits.writeMask.expect(1.U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.AnyHitRequiredReason))
      dut.io.traverseWriteback.bits.issuePc.expect("h180".U)
      assert(serviced.exists(request => request.privatePort && request.write),
        "frontier/instance private commits were not observed")
      assert(serviced.count(request => !request.privatePort && request.write) == 3,
        "candidate publication did not issue exactly three PDS sector writes")

      assert(loadWord(globalMemory, pdsAddress + 0x60) == fp(5.0f))
      assert(loadWord(globalMemory, pdsAddress + 0x64) == 4)
      assert(loadWord(globalMemory, pdsAddress + 0x68) == 5)
      assert(loadWord(globalMemory, pdsAddress + 0x6c) == 188)
      assert(loadDword(globalMemory, pdsAddress + 0x70) == tlas + 0x100)
      val metadata = loadWord(globalMemory, pdsAddress + 0x78)
      assert((metadata & 3) == 1)
      assert(((metadata >> 2) & 0xff) == 0xfe)
      assert((metadata & (BigInt(1) << 25)) == 0)
      assert(loadDword(globalMemory, pdsAddress + 0x80) == blas + 0x80)
      assert(loadWord(globalMemory, pdsAddress + 0x88) == 55)
      assert(loadWord(globalMemory, pdsAddress + 0xa0) == fp(0.25f))
      assert(loadWord(globalMemory, pdsAddress + 0xa4) == fp(0.5f))

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.resident(0).liveRequestMask.expect(1.U)
      dut.io.resident(0).terminalMask.expect(0.U)
      dut.io.protocolFault.valid.expect(false.B)

      // Model the compiler-generated any-hit accept epilogue.  It promotes the
      // consumed S3-S5 candidate into formal S6-S8, marks the committed view,
      // then overwrites S3 with the normalized shader-return effect.
      for (index <- 0 until 24) {
        storeWord(globalMemory, pdsAddress + 0xc0 + index * 4,
          loadWord(globalMemory, pdsAddress + 0x60 + index * 4))
      }
      storeWord(globalMemory, pdsAddress + 0xd8,
        loadWord(globalMemory, pdsAddress + 0xd8) | (BigInt(1) << 25))
      for (offset <- 0x60 until 0x80 by 4) {
        storeWord(globalMemory, pdsAddress + offset, 0)
      }
      storeWord(globalMemory, pdsAddress + 0x60, 1) // commit, continue
      storeWord(globalMemory, pdsAddress + 0x64, fp(5.0f))

      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(8.U)
      dut.io.issueHeader.bits.issuePc.poke("h184".U)
      dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, pdsAddress)
      sendBeat(dut, RtIssueAddressKind.Private, privateAddress)

      val resumed = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 400) {
        if (dut.io.privateRequest.valid.peek().litToBoolean ||
          dut.io.globalRequest.valid.peek().litToBoolean) {
          resumed += serviceOne(dut, privateMemory, globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }
      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        "production RtCore did not finish after the Spike any-hit accept; " +
          s"serviced=${resumed.mkString("[", ", ", "]")} " +
          s"residentState=${dut.io.resident(0).state.peek().litValue} " +
          s"currentTraverse=${dut.io.resident(0).currentTraverseValid.peek().litToBoolean}")
      dut.io.traverseWriteback.bits.destinationVreg.expect(8.U)
      dut.io.traverseWriteback.bits.writeMask.expect(1.U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      dut.io.traverseWriteback.bits.issuePc.expect("h184".U)
      assert(resumed.count(_.destinationKind == RtMemDestinationKind.Resume.litValue) == 3,
        "resume did not acquire private P1, S3 and S6 exactly once")
      assert(loadWord(privateMemory, privateAddress + 0x34) == fp(5.0f))
      assert((loadWord(privateMemory, privateAddress + 0x3c) & (BigInt(1) << 8)) != 0)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect(1.U)
      dut.io.protocolFault.valid.expect(false.B)
    }
  }
}
