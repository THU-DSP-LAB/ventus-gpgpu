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
    }
    dut.io.memoryRequest.ready.poke(true.B)
    dut.io.memoryResponse.valid.poke(false.B)
    dut.io.memoryResponse.bits.data.poke(0.U)
    dut.io.memoryResponse.bits.accessFault.poke(false.B)
    dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
    dut.io.memoryResponse.bits.fragmentValid.poke(0.U)
    dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
    dut.io.memoryResponse.bits.ownerRequestIndex.poke(0.U)
    dut.io.memoryResponse.bits.destinationIndex.poke(0.U)
    dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
    dut.io.traverseWriteback.ready.poke(false.B)
    dut.io.releaseCompletion.ready.poke(true.B)
    dut.io.protocolFault.ready.poke(true.B)
  }

  private def sendBeat(
    dut: RtProductionCore,
    kind: UInt,
    address: BigInt,
    beatIndex: Int = 0
  ): Unit = {
    dut.io.issueLaneBeat.bits.addressKind.poke(kind)
    dut.io.issueLaneBeat.bits.beatIndex.poke(beatIndex.U)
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
    dut.io.memoryRequest.ready.poke(false.B)
    var idle = 0
    while (!dut.io.memoryRequest.valid.peek().litToBoolean && idle < idleLimit) {
      dut.io.protocolFault.valid.expect(false.B)
      dut.clock.step()
      idle += 1
    }
    assert(idle < idleLimit, s"no RT memory request appeared within $idleLimit cycles")

    val privatePort = dut.io.memoryRequest.bits.accessKind.peek().litValue == 0
    val request = dut.io.memoryRequest
    val response = dut.io.memoryResponse
    val memory = if (privatePort) privateMemory else globalMemory
    val block = request.bits.blockAddress.peek().litValue
    val isWrite = request.bits.isWrite.peek().litToBoolean
    val data = request.bits.data.peek().litValue
    val byteMask = request.bits.byteMask.peek().litValue
    val fragments = request.bits.fragmentValid.peek().litValue
    val destination = request.bits.destinationKind.peek().litValue
    val operandRole = request.bits.operandRole.peek().litValue
    val owner = request.bits.ownerRequestIndex.peek().litValue
    val destinationIndex = request.bits.destinationIndex.peek().litValue
    val oldLine = memory.getOrElse(block, BigInt(0))
    dut.io.memoryRequest.ready.poke(true.B)
    dut.clock.step()
    dut.io.memoryRequest.ready.poke(false.B)

    if (isWrite) {
      memory(block) = applyWrite(oldLine, data, byteMask)
    }
    response.bits.data.poke((if (isWrite) BigInt(0) else oldLine).U)
    response.bits.accessFault.poke(false.B)
    response.bits.isWriteAck.poke(isWrite.B)
    response.bits.fragmentValid.poke(fragments.U)
    response.bits.destinationKind.poke(destination.U)
    response.bits.operandRole.poke(operandRole.U)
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

  private case class TlasBlasFixture(
    privateMemory: collection.mutable.Map[BigInt, BigInt],
    globalMemory: collection.mutable.Map[BigInt, BigInt],
    privateAddress: BigInt,
    pdsAddress: BigInt,
    tlas: BigInt,
    blas: BigInt)

  private case class MultiInstanceFixture(
    privateMemory: collection.mutable.Map[BigInt, BigInt],
    globalMemory: collection.mutable.Map[BigInt, BigInt],
    privateAddress: BigInt,
    pdsAddress: BigInt,
    tlas: BigInt,
    nearBlas: BigInt,
    farBlas: BigInt)

  private def opaqueTriangle(blas: BigInt, primitiveOffset: Int,
                             z: Float, primitiveIndex: Int,
                             geometryIndex: Int): BigInt = {
    var triangle = BigInt(0)
    val vertices = Seq(
      Seq(-1.0f, -1.0f, z),
      Seq(1.0f, -1.0f, z),
      Seq(0.0f, 1.0f, z))
    for (vertex <- vertices.indices; axis <- 0 until 3) {
      triangle = word(triangle, vertex * 0x0c + axis * 4,
        fp(vertices(vertex)(axis)))
    }
    triangle = word(triangle, 0x24, primitiveIndex)
    triangle = word(triangle, 0x28, geometryIndex)
    triangle = word(triangle, 0x2c, 2)
    triangle = word(triangle, 0x30, 1) // opaque geometry
    triangle = word(triangle, 0x34, 55)
    triangle = dword(triangle, 0x38, blas + 0x1000 + primitiveOffset)
    triangle
  }

  private def traceInput(tlas: BigInt): BigInt = {
    var input = BigInt(0)
    input = dword(input, 0x00, tlas)
    input = word(input, 0x2c, fp(0.0f))
    for (axis <- 0 until 3) {
      input = word(input, 0x20 + axis * 4, fp(0.0f))
      input = word(input, 0x30 + axis * 4,
        if (axis == 2) fp(1.0f) else fp(0.0f))
    }
    word(input, 0x3c, fp(100.0f))
  }

  /** Minimal TLAS -> identity instance -> BLAS triangle scene.  Its two ray
    * flag profiles model the paths used by SaschaWillems raytracingshadows:
    * a normal primary ray and an opaque terminate-on-first-hit shadow ray. */
  private def opaqueTlasBlasFixture(rayFlags: BigInt): TlasBlasFixture = {
    val privateMemory = collection.mutable.Map.empty[BigInt, BigInt]
    val globalMemory = collection.mutable.Map.empty[BigInt, BigInt]
    val privateAddress = BigInt("1000", 16)
    val pdsAddress = BigInt("2000", 16)
    val tlas = BigInt("80000000", 16)
    val blas = BigInt("81000000", 16)

    var privateLine = BigInt("81", 16)
    privateLine = word(privateLine, 0x30, fp(0.0f))
    privateLine = word(privateLine, 0x34, fp(100.0f))
    privateLine = word(privateLine, 0x38, rayFlags)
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
    globalMemory(pdsAddress) = traceInput(tlas)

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

    globalMemory(blas + 0x80) = opaqueTriangle(
      blas, primitiveOffset = 0x80, z = 5.0f,
      primitiveIndex = 188, geometryIndex = 5)

    TlasBlasFixture(privateMemory, globalMemory, privateAddress,
      pdsAddress, tlas, blas)
  }

  /** VTAS V2 permits non-Box4 records to begin immediately after the 80-byte
    * header.  Root references 0x53 (instance) and 0x52 (triangle) therefore
    * span two current-L1D blocks and exercise production operand assembly. */
  private def unalignedRootInstanceFixture(): TlasBlasFixture = {
    val fixture = opaqueTlasBlasFixture(rayFlags = 0)
    fixture.privateMemory(fixture.privateAddress) = word(
      fixture.privateMemory(fixture.privateAddress), 0x00, BigInt("53", 16))

    var instance = fixture.globalMemory(fixture.tlas + 0x100)
    instance = word(instance, 0x1c, BigInt("ffffffff", 16))
    fixture.globalMemory.remove(fixture.tlas + 0x80)
    fixture.globalMemory.remove(fixture.tlas + 0x100)

    var header = BigInt(0)
    header = word(header, 0x00, BigInt("53415456", 16))
    header = word(header, 0x04, BigInt("00500002", 16))
    header = word(header, 0x08, 2)
    header = word(header, 0x10, BigInt("53", 16))
    header = word(header, 0x14, 1)
    header = word(header, 0x18, BigInt("50", 16))
    header = word(header, 0x1c, BigInt("80", 16))

    val firstInstanceBytes = 0x80 - 0x50
    val firstInstanceMask = (BigInt(1) << (firstInstanceBytes * 8)) - 1
    val lineMask = (BigInt(1) << 1024) - 1
    fixture.globalMemory(fixture.tlas) =
      (header | ((instance & firstInstanceMask) << (0x50 * 8))) & lineMask
    fixture.globalMemory(fixture.tlas + 0x80) =
      instance >> (firstInstanceBytes * 8)

    var triangle = fixture.globalMemory(fixture.blas + 0x80)
    triangle = dword(triangle, 0x38, fixture.blas + 0x1050)
    fixture.globalMemory.remove(fixture.blas + 0x80)
    var blasHeader = fixture.globalMemory(fixture.blas)
    blasHeader = word(blasHeader, 0x10, BigInt("52", 16))
    blasHeader = word(blasHeader, 0x14, 1)
    blasHeader = word(blasHeader, 0x18, BigInt("50", 16))
    blasHeader = word(blasHeader, 0x1c, BigInt("40", 16))
    fixture.globalMemory(fixture.blas) =
      (blasHeader | ((triangle & firstInstanceMask) << (0x50 * 8))) & lineMask
    fixture.globalMemory(fixture.blas + 0x80) =
      triangle >> (firstInstanceBytes * 8)
    fixture
  }

  /** A workload-shaped BLAS with two simultaneously eligible children.  The
    * near opaque triangle must commit at t=5.  A normal ray then consumes the
    * deferred far child with the contracted tmax, whereas a terminate ray
    * must discard it without issuing its memory read. */
  private def multiCandidateOpaqueTlasBlasFixture(
    rayFlags: BigInt): TlasBlasFixture = {
    val fixture = opaqueTlasBlasFixture(rayFlags)

    var blasHeader = fixture.globalMemory(fixture.blas)
    blasHeader = word(blasHeader, 0x10, BigInt("81", 16))
    blasHeader = word(blasHeader, 0x14, 3)
    blasHeader = word(blasHeader, 0x1c, BigInt("1b0", 16))
    fixture.globalMemory(fixture.blas) = blasHeader

    var rootBox = BigInt(0)
    rootBox = word(rootBox, 0x00, BigInt("102", 16))
    rootBox = word(rootBox, 0x04, BigInt("182", 16))
    for (child <- 2 until 4) {
      rootBox = word(rootBox, child * 4, BigInt("ffffffff", 16))
    }
    for (child <- 0 until 2) {
      Seq(-1.0f, -1.0f, if (child == 0) 4.0f else 6.0f)
        .zipWithIndex.foreach { case (value, axis) =>
          rootBox = word(rootBox, 0x10 + axis * 0x10 + child * 4, fp(value))
        }
      Seq(1.0f, 1.0f, if (child == 0) 6.0f else 8.0f)
        .zipWithIndex.foreach { case (value, axis) =>
          rootBox = word(rootBox, 0x40 + axis * 0x10 + child * 4, fp(value))
        }
    }
    rootBox = word(rootBox, 0x70, BigInt("ffffffff", 16))
    rootBox |= BigInt("ff", 16) << (0x74 * 8)
    rootBox |= BigInt(1) << (0x75 * 8)
    fixture.globalMemory(fixture.blas + 0x80) = rootBox
    fixture.globalMemory(fixture.blas + 0x100) = opaqueTriangle(
      fixture.blas, primitiveOffset = 0x100, z = 5.0f,
      primitiveIndex = 188, geometryIndex = 5)
    fixture.globalMemory(fixture.blas + 0x180) = opaqueTriangle(
      fixture.blas, primitiveOffset = 0x180, z = 7.0f,
      primitiveIndex = 199, geometryIndex = 6)
    fixture
  }

  /** Procedural counterpart of the maintained raytracingintersection
    * workload: the BLAS root is one AABB that requires an intersection-shader
    * report before traversal can establish a formal committed hit. */
  private def proceduralTlasBlasFixture(): TlasBlasFixture = {
    val fixture = opaqueTlasBlasFixture(rayFlags = 0)

    var blasHeader = fixture.globalMemory(fixture.blas)
    blasHeader = word(blasHeader, 0x10, BigInt("84", 16))
    fixture.globalMemory(fixture.blas) = blasHeader

    var aabb = BigInt(0)
    Seq(-1.0f, -1.0f, 4.0f).zipWithIndex.foreach { case (value, axis) =>
      aabb = word(aabb, axis * 4, fp(value))
    }
    Seq(1.0f, 1.0f, 6.0f).zipWithIndex.foreach { case (value, axis) =>
      aabb = word(aabb, 0x0c + axis * 4, fp(value))
    }
    aabb = word(aabb, 0x18, 188)
    aabb = word(aabb, 0x1c, 5)
    aabb = word(aabb, 0x28, 0) // non-opaque procedural geometry
    aabb = word(aabb, 0x2c, 0)
    aabb = dword(aabb, 0x30, fixture.blas + 0x80)
    fixture.globalMemory(fixture.blas + 0x80) = aabb
    fixture
  }

  /** Two TLAS instances force a BLAS return between candidates.  Both use
    * non-unit transforms, so reusing the first object-space ray instead of
    * reloading the immutable public input produces a different second ray. */
  private def transformedMultiInstanceFixture(): MultiInstanceFixture = {
    val privateMemory = collection.mutable.Map.empty[BigInt, BigInt]
    val globalMemory = collection.mutable.Map.empty[BigInt, BigInt]
    val privateAddress = BigInt("1000", 16)
    val pdsAddress = BigInt("2000", 16)
    val tlas = BigInt("80000000", 16)
    val nearBlas = BigInt("81000000", 16)
    val farBlas = BigInt("82000000", 16)

    var privateLine = BigInt("81", 16)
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
    globalMemory(pdsAddress) = traceInput(tlas)

    var rootBox = BigInt(0)
    rootBox = word(rootBox, 0x00, BigInt("103", 16))
    rootBox = word(rootBox, 0x04, BigInt("183", 16))
    for (child <- 2 until 4) {
      rootBox = word(rootBox, child * 4, BigInt("ffffffff", 16))
    }
    for (child <- 0 until 2) {
      Seq(-2.0f, -2.0f, if (child == 0) 3.0f else 5.0f)
        .zipWithIndex.foreach { case (value, axis) =>
          rootBox = word(rootBox, 0x10 + axis * 0x10 + child * 4, fp(value))
        }
      Seq(2.0f, 2.0f, if (child == 0) 5.0f else 7.0f)
        .zipWithIndex.foreach { case (value, axis) =>
          rootBox = word(rootBox, 0x40 + axis * 0x10 + child * 4, fp(value))
        }
    }
    rootBox = word(rootBox, 0x70, BigInt("ffffffff", 16))
    rootBox |= BigInt("ff", 16) << (0x74 * 8)
    rootBox |= BigInt(1) << (0x75 * 8)
    globalMemory(tlas + 0x80) = rootBox

    def instance(blas: BigInt, customIndex: Int, instanceIndex: Int,
                 parentEdge: Int, objectToWorld: Seq[Float],
                 worldToObject: Seq[Float]): BigInt = {
      var record = BigInt(0)
      record = dword(record, 0x00, blas)
      record = word(record, 0x08, customIndex)
      record = word(record, 0x0c, BigInt("ff", 16))
      record = word(record, 0x10, instanceIndex + 4)
      record = word(record, 0x14, 0)
      record = word(record, 0x18, instanceIndex)
      record = word(record, 0x1c, parentEdge)
      objectToWorld.zipWithIndex.foreach { case (value, element) =>
        record = word(record, 0x20 + element * 4, fp(value))
      }
      worldToObject.zipWithIndex.foreach { case (value, element) =>
        record = word(record, 0x50 + element * 4, fp(value))
      }
      record
    }

    globalMemory(tlas + 0x100) = instance(
      nearBlas, customIndex = 10, instanceIndex = 0, parentEdge = 0x80,
      objectToWorld = Seq(
        2.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 0.5f, 0.0f, 0.0f,
        0.0f, 0.0f, 2.0f, 0.0f),
      worldToObject = Seq(
        0.5f, 0.0f, 0.0f, 0.0f,
        0.0f, 2.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 0.5f, 0.0f))
    globalMemory(tlas + 0x180) = instance(
      farBlas, customIndex = 20, instanceIndex = 1, parentEdge = 0x81,
      objectToWorld = Seq(
        0.5f, 0.0f, 0.0f, 0.0f,
        0.0f, 2.0f, 0.0f, 0.0f,
        0.0f, 0.0f, 0.5f, 4.0f),
      worldToObject = Seq(
        2.0f, 0.0f, 0.0f, 0.0f,
        0.0f, 0.5f, 0.0f, 0.0f,
        0.0f, 0.0f, 2.0f, -8.0f))

    def installBlas(base: BigInt, objectZ: Float, primitiveIndex: Int,
                    geometryIndex: Int, instanceIndex: Int): Unit = {
      var header = BigInt(0)
      header = word(header, 0x00, BigInt("53415456", 16))
      header = word(header, 0x04, BigInt("00500002", 16))
      header = word(header, 0x08, 1)
      header = word(header, 0x10, BigInt("82", 16))
      header = word(header, 0x14, 1)
      header = word(header, 0x18, BigInt("50", 16))
      header = word(header, 0x1c, BigInt("70", 16))
      globalMemory(base) = header
      var triangle = opaqueTriangle(base, 0x80, objectZ,
        primitiveIndex, geometryIndex)
      triangle = word(triangle, 0x30, 0) // non-opaque: publish any-hit
      triangle = word(triangle, 0x34, instanceIndex)
      globalMemory(base + 0x80) = triangle
    }
    installBlas(nearBlas, 2.0f, 100, 10, 0)
    installBlas(farBlas, 4.0f, 200, 20, 1)

    MultiInstanceFixture(privateMemory, globalMemory, privateAddress,
      pdsAddress, tlas, nearBlas, farBlas)
  }

  private def issueSingleTraversal(
    dut: RtProductionCore,
    fixture: TlasBlasFixture,
    destinationVreg: Int,
    issuePc: Int): Unit = {
    dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
    dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
    dut.io.issueHeader.bits.destinationVreg.poke(destinationVreg.U)
    dut.io.issueHeader.bits.issuePc.poke(issuePc.U)
    dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
    dut.io.issueHeader.valid.poke(true.B)
    dut.io.issueHeader.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueHeader.valid.poke(false.B)
    sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress)
    sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress)
  }

  private def runSaschaOpaqueProfile(terminateOnFirstHit: Boolean,
                                     multiCandidate: Boolean = false,
                                     unalignedRootInstance: Boolean = false): Unit = {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val rayFlags = if (terminateOnFirstHit) BigInt(1 << 2) else BigInt(0)
      val fixture = if (unalignedRootInstance) {
        unalignedRootInstanceFixture()
      } else if (multiCandidate) {
        multiCandidateOpaqueTlasBlasFixture(rayFlags)
      } else {
        opaqueTlasBlasFixture(rayFlags)
      }
      issueSingleTraversal(dut, fixture,
        destinationVreg = if (multiCandidate) {
          if (terminateOnFirstHit) 12 else 11
        } else if (terminateOnFirstHit) 10 else 9,
        issuePc = if (multiCandidate) {
          if (terminateOnFirstHit) 0x1ac else 0x1a8
        } else if (terminateOnFirstHit) 0x1a4 else 0x1a0)

      val serviced = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      var cycles = 0
      // Multi-candidate traversal now drains pipelined transform/triangle
      // dependencies; keep a bounded liveness guard, not the old FSM budget.
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 1600) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          serviced += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          assert(!dut.io.protocolFault.valid.peek().litToBoolean,
            s"unexpected protocol fault cause=0x${dut.io.protocolFault.bits.cause.peek().litValue.toString(16)} " +
              s"after serviced=${serviced.mkString("[", ", ", "]")}")
          dut.clock.step()
        }
        cycles += 1
      }

      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        s"Sascha opaque profile timed out terminate=$terminateOnFirstHit " +
          s"serviced=${serviced.mkString("[", ", ", "]")}")
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      dut.io.traverseWriteback.bits.destinationVreg.expect(
        (if (multiCandidate) {
          if (terminateOnFirstHit) 12 else 11
        } else if (terminateOnFirstHit) 10 else 9).U)
      dut.io.traverseWriteback.bits.issuePc.expect(
        (if (multiCandidate) {
          if (terminateOnFirstHit) 0x1ac else 0x1a8
        } else if (terminateOnFirstHit) 0x1a4 else 0x1a0).U)

      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x34) ==
        BigInt("409fffff", 16))
      assert((loadWord(fixture.privateMemory, fixture.privateAddress + 0x3c) &
        (BigInt(1) << 8)) != 0)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc0) ==
        BigInt("409fffff", 16))
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc4) == 4,
        "committed hit lost the nonzero instance SBT contribution")
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc8) == 5)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xcc) == 188)
      val expectedPrimitiveRef = fixture.blas +
        (if (unalignedRootInstance) 0x50 else if (multiCandidate) 0x100 else 0x80)
      assert(loadDword(fixture.globalMemory, fixture.pdsAddress + 0xe0) ==
        expectedPrimitiveRef)

      val pdsInputReads = serviced.count(request => !request.privatePort &&
        !request.write && request.blockAddress ==
          (fixture.pdsAddress & ~BigInt(0x7f)))
      assert(pdsInputReads == (if (terminateOnFirstHit) 0 else 1),
        s"TLAS return PDS input read count was $pdsInputReads " +
          s"terminate=$terminateOnFirstHit")

      if (multiCandidate) {
        val nearReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.blas + 0x100)
        val farReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.blas + 0x180)
        assert(nearReads == 1,
          s"near multi-child triangle read count was $nearReads")
        assert(farReads == (if (terminateOnFirstHit) 0 else 1),
          s"far multi-child triangle read count was $farReads " +
            s"terminate=$terminateOnFirstHit")
      }

      if (unalignedRootInstance) {
        val instanceHeadReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.tlas)
        val instanceTailReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.tlas + 0x80)
        assert(instanceHeadReads == 2 && instanceTailReads == 2,
          s"unaligned root instance was not assembled on enter and return: " +
            s"head=$instanceHeadReads tail=$instanceTailReads")
        val blasHeadReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.blas)
        val primitiveTailReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.blas + 0x80)
        assert(blasHeadReads == 2 && primitiveTailReads == 1,
          s"unaligned root triangle was not assembled after the BLAS header: " +
            s"head=$blasHeadReads tail=$primitiveTailReads")
      } else {
        val instanceReads = serviced.count(request => !request.privatePort &&
          !request.write && request.blockAddress == fixture.tlas + 0x100)
        if (terminateOnFirstHit) {
          assert(instanceReads == 1,
            s"terminate-on-first-hit unexpectedly returned through TLAS: reads=$instanceReads")
        } else {
          assert(instanceReads == 2,
            s"primary opaque hit did not execute protected BLAS return: reads=$instanceReads")
        }
      }

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect(1.U)
      dut.io.protocolFault.valid.expect(false.B)
    }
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
      waitFor(dut.io.memoryRequest.valid, dut.clock, 80)
      dut.io.memoryRequest.bits.isWrite.expect(false.B)
      dut.io.memoryRequest.bits.blockAddress.expect("h1000".U)
      dut.io.memoryRequest.bits.fragmentValid.expect("b0011".U)
      dut.io.memoryRequest.bits.destinationKind.expect(RtMemDestinationKind.Operand)
      val owner = dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue
      val frontierSlot = dut.io.memoryRequest.bits.destinationIndex.peek().litValue
      dut.clock.step()
      dut.io.memoryResponse.bits.data.poke(privateLine.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("b0011".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(frontierSlot.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      waitFor(dut.io.memoryResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

      waitFor(dut.io.memoryRequest.valid, dut.clock, 80)
      dut.io.memoryRequest.bits.isWrite.expect(false.B)
      dut.io.memoryRequest.bits.blockAddress.expect("h1000".U)
      dut.io.memoryRequest.bits.fragmentValid.expect("b0111".U)
      dut.io.memoryRequest.bits.ownerRequestIndex.expect(owner.U)
      val slot = dut.io.memoryRequest.bits.destinationIndex.peek().litValue
      dut.clock.step()
      dut.io.memoryResponse.bits.data.poke(privateLine.U)
      dut.io.memoryResponse.bits.fragmentValid.poke("b0111".U)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(slot.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
      waitFor(dut.io.memoryResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

      waitFor(dut.io.memoryRequest.valid, dut.clock, 80)
      dut.io.memoryRequest.bits.isWrite.expect(false.B)
      dut.io.memoryRequest.bits.blockAddress.expect("h80000080".U)
      dut.io.memoryRequest.bits.fragmentValid.expect("b1111".U)
      dut.io.memoryRequest.bits.ownerRequestIndex.expect(owner.U)
      dut.io.memoryRequest.bits.destinationIndex.expect(slot.U)
      dut.clock.step()

      var emptyBox = BigInt(0)
      for (child <- 0 until 4) {
        emptyBox = word(emptyBox, child * 4, BigInt("ffffffff", 16))
      }
      emptyBox = word(emptyBox, 0x70, BigInt("ffffffff", 16))
      emptyBox |= BigInt("ff", 16) << (0x74 * 8)
      emptyBox |= BigInt(1) << (0x75 * 8)
      dut.io.memoryResponse.bits.data.poke(emptyBox.U)
      dut.io.memoryResponse.bits.accessFault.poke(false.B)
      dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
      dut.io.memoryResponse.bits.fragmentValid.poke("b1111".U)
      dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
      dut.io.memoryResponse.bits.ownerRequestIndex.poke(owner.U)
      dut.io.memoryResponse.bits.destinationIndex.poke(slot.U)
      dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.Scene)
      dut.io.memoryResponse.valid.poke(true.B)
      waitFor(dut.io.memoryResponse.ready, dut.clock, 20)
      dut.clock.step()
      dut.io.memoryResponse.valid.poke(false.B)

      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 300) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          dut.io.memoryRequest.bits.isWrite.expect(false.B)
        }
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          dut.io.memoryRequest.bits.isWrite.expect(false.B)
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

  "two live lanes preserve independent operand-slot progress through an instance traversal" in {
    val concurrentSchedulers = RtTargetSchedulerSetParams(params, 2, 2, 2, 2)
    test(new RtProductionCore(params, Some(concurrentSchedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = opaqueTlasBlasFixture(rayFlags = 0)
      val secondPrivate = fixture.privateAddress + 0x80
      val secondPds = fixture.pdsAddress + 0x180
      fixture.privateMemory(secondPrivate) = fixture.privateMemory(fixture.privateAddress)
      fixture.globalMemory(secondPds) = traceInput(fixture.tlas)

      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(13.U)
      dut.io.issueHeader.bits.issuePc.poke("h1b0".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
      sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Private, secondPrivate, beatIndex = 1)

      val serviced = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 1600) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          serviced += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }

      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        s"two-lane traversal timed out after requests=${serviced.mkString("[", ", ", "]")}")
      dut.io.traverseWriteback.bits.writeMask.expect("b11".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      dut.io.traverseWriteback.bits.result(1).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      assert(serviced.map(_.owner).distinct.size == 2,
        s"two-lane traversal did not preserve two request owners: $serviced")
      dut.io.protocolFault.valid.expect(false.B)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect("b11".U)

      dut.io.releaseCompletion.ready.poke(false.B)
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Release)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(0.U)
      dut.io.issueHeader.bits.issuePc.poke("h1b4".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
      dut.io.releaseCommit.valid.expect(true.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.clock.step()
      dut.io.releaseCommit.valid.expect(false.B)
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()
      dut.io.releaseCompletion.valid.expect(false.B)

      println("RT_SEMANTIC_MULTILANE {\"schema\":\"ventus_native_multilane_v1\"," +
        "\"case\":\"production_full_mask_terminal_aggregate\"," +
        "\"component\":\"RtProductionCore\",\"original_mask\":3," +
        "\"lane_ids\":[0,1],\"distinct_request_owners\":2," +
        "\"rounds\":[{\"issue_mask\":3,\"aggregate_mask\":3," +
        "\"terminal_mask\":3,\"continuation_mask\":0}]," +
        "\"final_live_mask\":0,\"final_terminal_mask\":3," +
        "\"release_mask\":3,\"release_commit_before_notify\":true}")
    }
  }

  "atomic initial reads survive a full ingress and reverse-order responses through terminal" in {
    val concurrentSchedulers = RtTargetSchedulerSetParams(params, 2, 2, 2, 2)
    test(new RtProductionCore(params, Some(concurrentSchedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = opaqueTlasBlasFixture(rayFlags = 0)
      val secondPrivate = fixture.privateAddress + 0x80
      val secondPds = fixture.pdsAddress + 0x180
      fixture.privateMemory(secondPrivate) = fixture.privateMemory(fixture.privateAddress)
      fixture.globalMemory(secondPds) = traceInput(fixture.tlas)

      dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(16.U)
      dut.io.issueHeader.bits.issuePc.poke("h1d0".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
      sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Private, secondPrivate, beatIndex = 1)

      case class DelayedPrivate(block: BigInt, owner: BigInt,
                                destination: BigInt, fragments: BigInt)
      val delayed = collection.mutable.ArrayBuffer.empty[DelayedPrivate]
      // Leave the first read held while a second lane is eligible to issue.
      // No duplicate pop/reservation may occur during prolonged backpressure.
      waitFor(dut.io.memoryRequest.valid, dut.clock, 80)
      val heldBlock = dut.io.memoryRequest.bits.blockAddress.peek().litValue
      val heldOwner = dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue
      for (_ <- 0 until 12) {
        dut.io.memoryRequest.valid.expect(true.B)
      dut.io.memoryRequest.bits.accessKind.expect(0.U)
        dut.io.memoryRequest.bits.blockAddress.expect(heldBlock.U)
        dut.io.memoryRequest.bits.ownerRequestIndex.expect(heldOwner.U)
        dut.io.traverseWriteback.valid.expect(false.B)
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
      }
      dut.io.memoryRequest.ready.poke(true.B)
      var acceptCycles = 0
      while (delayed.size < 2 && acceptCycles < 160) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          delayed += DelayedPrivate(
            dut.io.memoryRequest.bits.blockAddress.peek().litValue,
            dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue,
            dut.io.memoryRequest.bits.destinationIndex.peek().litValue,
            dut.io.memoryRequest.bits.fragmentValid.peek().litValue)
        }
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
        acceptCycles += 1
      }
      assert(delayed.size == 2,
        s"did not buffer two independent private requests: $delayed")
      assert(delayed.map(_.owner).distinct.size == 2,
        s"buffered requests did not preserve two owners: $delayed")
      assert(delayed.map(_.block).toSet == Set(fixture.privateAddress, secondPrivate))
      dut.io.memoryRequest.ready.poke(false.B)

      // No issued-event drain is necessary; masks were installed at issue.
      // Return the younger owner's data first to exercise destination routing.
      delayed.reverse.foreach { request =>
        dut.io.memoryResponse.bits.data.poke(
          fixture.privateMemory.getOrElse(request.block, BigInt(0)).U)
        dut.io.memoryResponse.bits.accessFault.poke(false.B)
        dut.io.memoryResponse.bits.isWriteAck.poke(false.B)
        dut.io.memoryResponse.bits.fragmentValid.poke(request.fragments.U)
        dut.io.memoryResponse.bits.destinationKind.poke(RtMemDestinationKind.Operand)
        dut.io.memoryResponse.bits.ownerRequestIndex.poke(request.owner.U)
        dut.io.memoryResponse.bits.destinationIndex.poke(request.destination.U)
        dut.io.memoryResponse.bits.operandRole.poke(RtMemOperandRole.RayState)
      dut.io.memoryResponse.valid.poke(true.B)
        waitFor(dut.io.memoryResponse.ready, dut.clock, 40)
        dut.clock.step()
        dut.io.memoryResponse.valid.poke(false.B)
      }
      dut.io.protocolFault.valid.expect(false.B)
      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 1600) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }
      dut.io.traverseWriteback.valid.expect(true.B)
      dut.io.traverseWriteback.bits.writeMask.expect(3.U)
      for (lane <- 0 until 2) {
        dut.io.traverseWriteback.bits.result(lane).expect(
          RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      }
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "two resident warps preserve independent owners through concurrent instance traversals" in {
    val concurrentSchedulers = RtTargetSchedulerSetParams(params, 2, 2, 2, 2)
    test(new RtProductionCore(params, Some(concurrentSchedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.io.placementValid(1).poke(true.B)
      dut.io.privateRegionBase(1).poke("h3000".U)
      dut.io.privateRegionLimit(1).poke("h4000".U)
      dut.clock.step()

      val fixture = opaqueTlasBlasFixture(rayFlags = 0)
      val secondPrivate = BigInt("3000", 16)
      val secondPds = BigInt("4000", 16)
      fixture.privateMemory(secondPrivate) = fixture.privateMemory(fixture.privateAddress)
      fixture.globalMemory(secondPds) = traceInput(fixture.tlas)

      def issueWarp(warp: Int, privateAddress: BigInt, pdsAddress: BigInt): Unit = {
        dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
        dut.io.issueHeader.bits.hardwareWarpId.poke(warp.U)
        dut.io.issueHeader.bits.destinationVreg.poke((14 + warp).U)
        dut.io.issueHeader.bits.issuePc.poke((0x1c0 + warp * 4).U)
        dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
        dut.io.issueHeader.valid.poke(true.B)
        var wait = 0
        while (!dut.io.issueHeader.ready.peek().litToBoolean && wait < 80) {
          dut.clock.step()
          wait += 1
        }
        assert(dut.io.issueHeader.ready.peek().litToBoolean)
        dut.clock.step()
        dut.io.issueHeader.valid.poke(false.B)
        sendBeat(dut, RtIssueAddressKind.Pds, pdsAddress)
        sendBeat(dut, RtIssueAddressKind.Private, privateAddress)
      }

      issueWarp(0, fixture.privateAddress, fixture.pdsAddress)
      issueWarp(1, secondPrivate, secondPds)

      val serviced = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      val completedWarps = collection.mutable.Set.empty[BigInt]
      var cycles = 0
      while (completedWarps.size < 2 && cycles < 2400) {
        if (dut.io.traverseWriteback.valid.peek().litToBoolean) {
          completedWarps += dut.io.traverseWriteback.bits.hardwareWarpId.peek().litValue
          dut.io.traverseWriteback.ready.poke(true.B)
          dut.clock.step()
          dut.io.traverseWriteback.ready.poke(false.B)
        } else if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          serviced += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }

      assert(completedWarps == collection.mutable.Set(BigInt(0), BigInt(1)),
        s"two-warp traversal did not complete: warps=$completedWarps " +
          s"requests=${serviced.mkString("[", ", ", "]")}")
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "Spike V5 TLAS-BLAS triangle fixture reaches an any-hit boundary with matching S3-S5 facts" in {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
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
      globalMemory(pdsAddress) = traceInput(tlas)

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
      triangle = dword(triangle, 0x38, blas + 0x480)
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
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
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

      assert(loadWord(globalMemory, pdsAddress + 0x60) ==
        BigInt("409fffff", 16))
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
      assert(loadWord(globalMemory, pdsAddress + 0xa0) ==
        BigInt("3e7fffff", 16))
      assert(loadWord(globalMemory, pdsAddress + 0xa4) ==
        BigInt("3effffff", 16))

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
      storeWord(globalMemory, pdsAddress + 0x64,
        BigInt("409fffff", 16))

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
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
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
      assert(resumed.count(request => !request.privatePort && !request.write &&
        request.destinationKind == RtMemDestinationKind.Operand.litValue &&
        request.blockAddress == (pdsAddress & ~BigInt(0x7f))) == 1,
        "TLAS return did not reload the original PDS trace input exactly once")
      assert(loadWord(privateMemory, privateAddress + 0x34) ==
        BigInt("409fffff", 16))
      assert((loadWord(privateMemory, privateAddress + 0x3c) & (BigInt(1) << 8)) != 0)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect(1.U)
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "Sascha primary-ray profile commits an opaque BLAS hit and returns through TLAS" in {
    runSaschaOpaqueProfile(terminateOnFirstHit = false)
  }

  "Sascha shadow-ray profile terminates on the first opaque BLAS hit" in {
    runSaschaOpaqueProfile(terminateOnFirstHit = true)
  }

  "Sascha primary ray drains a deferred BLAS child after closest-hit contraction" in {
    runSaschaOpaqueProfile(terminateOnFirstHit = false, multiCandidate = true)
  }

  "Sascha shadow ray discards a deferred BLAS child after first opaque hit" in {
    runSaschaOpaqueProfile(terminateOnFirstHit = true, multiCandidate = true)
  }

  "VTAS V2 root instance and triangle spanning current L1D blocks complete a hit" in {
    runSaschaOpaqueProfile(terminateOnFirstHit = false,
      unalignedRootInstance = true)
  }

  "procedural AABB accepts the shader-reported formal hit and resumes through TLAS" in {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = proceduralTlasBlasFixture()
      issueSingleTraversal(dut, fixture, destinationVreg = 13, issuePc = 0x1b0)

      val initial = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      var cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 700) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          initial += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }
      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        s"procedural traversal did not reach intersection boundary: $initial")
      dut.io.traverseWriteback.bits.destinationVreg.expect(13.U)
      dut.io.traverseWriteback.bits.issuePc.expect("h1b0".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.IntersectionRequiredReason))
      assert(initial.count(request => !request.privatePort && request.write) == 3,
        "procedural candidate publication did not write S3-S5 exactly once")

      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x60) == 0)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x68) == 5)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x6c) == 188)
      assert(loadDword(fixture.globalMemory, fixture.pdsAddress + 0x70) ==
        fixture.tlas + 0x100)
      val candidateMetadata = loadWord(
        fixture.globalMemory, fixture.pdsAddress + 0x78)
      assert((candidateMetadata & 3) == 2)
      assert((candidateMetadata & (BigInt(1) << 24)) != 0)
      assert((candidateMetadata & (BigInt(1) << 25)) == 0)
      assert(loadDword(fixture.globalMemory, fixture.pdsAddress + 0x80) ==
        fixture.blas + 0x80)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.resident(0).liveRequestMask.expect(1.U)

      // Model reportIntersectionEXT accepting t=5.  S6-S8 is the formal
      // committed authority; S3 is then reduced to the callback return effect.
      for (index <- 0 until 24) {
        storeWord(fixture.globalMemory, fixture.pdsAddress + 0xc0 + index * 4,
          loadWord(fixture.globalMemory, fixture.pdsAddress + 0x60 + index * 4))
      }
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0xc0, fp(5.0f))
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0xd8,
        candidateMetadata | (BigInt(1) << 25))
      for (offset <- 0x60 until 0x80 by 4) {
        storeWord(fixture.globalMemory, fixture.pdsAddress + offset, 0)
      }
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x60, 1)
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x64, fp(5.0f))

      dut.io.traverseWriteback.ready.poke(false.B)
      issueSingleTraversal(dut, fixture, destinationVreg = 14, issuePc = 0x1b4)

      val resumed = collection.mutable.ArrayBuffer.empty[ServicedRequest]
      cycles = 0
      while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < 500) {
        if (dut.io.memoryRequest.valid.peek().litToBoolean) {
          resumed += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
        } else {
          dut.io.protocolFault.valid.expect(false.B)
          dut.clock.step()
        }
        cycles += 1
      }
      assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
        s"procedural traversal did not finish after accepted report: $resumed")
      dut.io.traverseWriteback.bits.destinationVreg.expect(14.U)
      dut.io.traverseWriteback.bits.issuePc.expect("h1b4".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      assert(resumed.count(_.destinationKind ==
        RtMemDestinationKind.Resume.litValue) == 3,
        "procedural resume did not acquire private P1, S3 and S6 exactly once")
      assert(resumed.count(request => !request.privatePort && !request.write &&
        request.blockAddress == fixture.tlas + 0x100) == 1,
        "accepted procedural hit did not execute the protected BLAS return")
      assert(resumed.count(request => !request.privatePort && !request.write &&
        request.destinationKind == RtMemDestinationKind.Operand.litValue &&
        request.blockAddress == (fixture.pdsAddress & ~BigInt(0x7f))) == 1,
        "procedural TLAS return did not reload the original PDS trace input")
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x34) ==
        fp(5.0f))
      assert((loadWord(fixture.privateMemory, fixture.privateAddress + 0x3c) &
        (BigInt(1) << 8)) != 0)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc0) == fp(5.0f))
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc8) == 5)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xcc) == 188)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect(1.U)
      dut.io.protocolFault.valid.expect(false.B)
    }
  }

  "strict-subset resume closes omitted lane before retained traversal" in {
    val concurrentSchedulers = RtTargetSchedulerSetParams(params, 2, 2, 2, 2)
    test(new RtProductionCore(params, Some(concurrentSchedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = proceduralTlasBlasFixture()
      val secondPrivate = fixture.privateAddress + 0x80
      val secondPds = fixture.pdsAddress + 0x180
      fixture.privateMemory(secondPrivate) = fixture.privateMemory(fixture.privateAddress)
      fixture.globalMemory(secondPds) = traceInput(fixture.tlas)

      def issue(mask: BigInt, destinationVreg: Int, issuePc: Int): Unit = {
        dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
        dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
        dut.io.issueHeader.bits.destinationVreg.poke(destinationVreg.U)
        dut.io.issueHeader.bits.issuePc.poke(issuePc.U)
        dut.io.issueHeader.bits.activeLaneMask.poke(mask.U)
        dut.io.issueHeader.valid.poke(true.B)
        dut.io.issueHeader.ready.expect(true.B)
        dut.clock.step()
        dut.io.issueHeader.valid.poke(false.B)
        if ((mask & 1) != 0) {
          sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
          sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress, beatIndex = 0)
        }
        if ((mask & 2) != 0) {
          sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
          sendBeat(dut, RtIssueAddressKind.Private, secondPrivate, beatIndex = 1)
        }
      }

      def runBoundary(limit: Int): collection.mutable.ArrayBuffer[ServicedRequest] = {
        val requests = collection.mutable.ArrayBuffer.empty[ServicedRequest]
        var cycles = 0
        while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < limit) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            requests += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
          } else {
            dut.io.protocolFault.valid.expect(false.B)
            dut.clock.step()
          }
          cycles += 1
        }
        assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
          s"mask-shrink boundary timed out: $requests")
        requests
      }

      issue(mask = 3, destinationVreg = 13, issuePc = 0x1c0)
      val initial = runBoundary(limit = 1400)
      dut.io.traverseWriteback.bits.writeMask.expect("b11".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.IntersectionRequiredReason))
      dut.io.traverseWriteback.bits.result(1).expect(
        RtCompactResult(RtCompactResult.IntersectionRequiredReason))
      val request0 = dut.io.resident(0).laneRequestIndex(0).peek().litValue
      val request1 = dut.io.resident(0).laneRequestIndex(1).peek().litValue
      assert(request0 != request1)
      assert(initial.map(_.owner).distinct.size == 2)

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).liveRequestMask.expect("b11".U)
      dut.io.resident(0).shrinkClosedMask.expect(0.U)

      val candidateMetadata = loadWord(fixture.globalMemory, secondPds + 0x78)
      for (index <- 0 until 24) {
        storeWord(fixture.globalMemory, secondPds + 0xc0 + index * 4,
          loadWord(fixture.globalMemory, secondPds + 0x60 + index * 4))
      }
      storeWord(fixture.globalMemory, secondPds + 0xc0, fp(5.0f))
      storeWord(fixture.globalMemory, secondPds + 0xd8,
        candidateMetadata | (BigInt(1) << 25))
      for (offset <- 0x60 until 0x80 by 4) {
        storeWord(fixture.globalMemory, secondPds + offset, 0)
      }
      storeWord(fixture.globalMemory, secondPds + 0x60, 1)
      storeWord(fixture.globalMemory, secondPds + 0x64, fp(5.0f))

      issue(mask = 2, destinationVreg = 14, issuePc = 0x1c4)
      var cycles = 0
      while (!dut.io.resident(0).currentTraverseValid.peek().litToBoolean && cycles < 60) {
        dut.io.protocolFault.valid.expect(false.B)
        dut.clock.step()
        cycles += 1
      }
      assert(cycles < 60, "strict-subset resume did not commit")
      dut.io.resident(0).currentIssueMask.expect("b10".U)
      dut.io.resident(0).liveRequestMask.expect("b10".U)
      dut.io.resident(0).terminalMask.expect(0.U)
      dut.io.resident(0).shrinkClosedMask.expect("b01".U)
      dut.io.resident(0).laneRequestIndex(1).expect(request1.U)

      val resumed = runBoundary(limit = 1000)
      dut.io.traverseWriteback.bits.writeMask.expect("b10".U)
      dut.io.traverseWriteback.bits.result(1).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      assert(resumed.forall(_.owner == request1),
        s"omitted request reappeared after shrink: $resumed")

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect("b10".U)
      dut.io.resident(0).shrinkClosedMask.expect("b01".U)

      dut.io.releaseCompletion.ready.poke(false.B)
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Release)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(0.U)
      dut.io.issueHeader.bits.issuePc.poke("h1c8".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
      dut.io.releaseCommit.valid.expect(true.B)
      dut.clock.step()
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()
      dut.io.protocolFault.valid.expect(false.B)

      println("RT_MASK_SHRINK_PROBE {\"schema\":\"ventus_mask_shrink_probe_v2\"," +
        "\"case\":\"omitted_lane_mask_shrink\",\"original_mask\":3," +
        "\"next_mask\":2,\"live_mask_after_resume\":2," +
        "\"terminal_mask\":2,\"shrink_closed_mask\":1," +
        "\"omitted_request_released\":true," +
        "\"retained_request_preserved\":true," +
        "\"original_mask_release_passed\":true," +
        "\"common_contract_satisfied\":true}")
    }
  }

  "two procedural lanes aggregate every continuation round before terminal release" in {
    val concurrentSchedulers = RtTargetSchedulerSetParams(params, 2, 2, 2, 2)
    test(new RtProductionCore(params, Some(concurrentSchedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = proceduralTlasBlasFixture()
      val secondPrivate = fixture.privateAddress + 0x80
      val secondPds = fixture.pdsAddress + 0x180
      fixture.privateMemory(secondPrivate) = fixture.privateMemory(fixture.privateAddress)
      fixture.globalMemory(secondPds) = traceInput(fixture.tlas)

      def issue(destinationVreg: Int, issuePc: Int): Unit = {
        dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
        dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
        dut.io.issueHeader.bits.destinationVreg.poke(destinationVreg.U)
        dut.io.issueHeader.bits.issuePc.poke(issuePc.U)
        dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
        dut.io.issueHeader.valid.poke(true.B)
        dut.io.issueHeader.ready.expect(true.B)
        dut.clock.step()
        dut.io.issueHeader.valid.poke(false.B)
        sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
        sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
        sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress, beatIndex = 0)
        sendBeat(dut, RtIssueAddressKind.Private, secondPrivate, beatIndex = 1)
      }

      def runBoundary(limit: Int): collection.mutable.ArrayBuffer[ServicedRequest] = {
        val requests = collection.mutable.ArrayBuffer.empty[ServicedRequest]
        var cycles = 0
        while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < limit) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            requests += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
          } else {
            dut.io.protocolFault.valid.expect(false.B)
            dut.clock.step()
          }
          cycles += 1
        }
        assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
          s"two-lane procedural boundary timed out: $requests")
        requests
      }

      issue(destinationVreg = 13, issuePc = 0x1b0)
      val initial = runBoundary(limit = 1400)
      dut.io.traverseWriteback.bits.writeMask.expect("b11".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.IntersectionRequiredReason))
      dut.io.traverseWriteback.bits.result(1).expect(
        RtCompactResult(RtCompactResult.IntersectionRequiredReason))
      assert(initial.map(_.owner).distinct.size == 2,
        s"initial continuation round lost per-lane owners: $initial")
      assert(initial.count(request => !request.privatePort && request.write) == 6,
        "two-lane candidate publication did not write S3-S5 once per lane")

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.Active)
      dut.io.resident(0).currentTraverseValid.expect(false.B)
      dut.io.resident(0).liveRequestMask.expect("b11".U)
      dut.io.resident(0).terminalMask.expect(0.U)

      for (pds <- Seq(fixture.pdsAddress, secondPds)) {
        val candidateMetadata = loadWord(fixture.globalMemory, pds + 0x78)
        for (index <- 0 until 24) {
          storeWord(fixture.globalMemory, pds + 0xc0 + index * 4,
            loadWord(fixture.globalMemory, pds + 0x60 + index * 4))
        }
        storeWord(fixture.globalMemory, pds + 0xc0, fp(5.0f))
        storeWord(fixture.globalMemory, pds + 0xd8,
          candidateMetadata | (BigInt(1) << 25))
        for (offset <- 0x60 until 0x80 by 4) {
          storeWord(fixture.globalMemory, pds + offset, 0)
        }
        storeWord(fixture.globalMemory, pds + 0x60, 1)
        storeWord(fixture.globalMemory, pds + 0x64, fp(5.0f))
      }

      issue(destinationVreg = 14, issuePc = 0x1b4)
      val resumed = runBoundary(limit = 1000)
      dut.io.traverseWriteback.bits.writeMask.expect("b11".U)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      dut.io.traverseWriteback.bits.result(1).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      assert(resumed.map(_.owner).distinct.size == 2,
        s"resumed continuation round lost per-lane owners: $resumed")
      assert(resumed.count(_.destinationKind ==
        RtMemDestinationKind.Resume.litValue) == 6,
        "two-lane resume did not acquire P1, S3 and S6 once per lane")

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.traverseWriteback.ready.poke(false.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.resident(0).liveRequestMask.expect(0.U)
      dut.io.resident(0).terminalMask.expect("b11".U)

      dut.io.releaseCompletion.ready.poke(false.B)
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Release)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(0.U)
      dut.io.issueHeader.bits.issuePc.poke("h1b8".U)
      dut.io.issueHeader.bits.activeLaneMask.poke("b11".U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress, beatIndex = 0)
      sendBeat(dut, RtIssueAddressKind.Pds, secondPds, beatIndex = 1)
      dut.io.releaseCommit.valid.expect(true.B)
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.clock.step()
      dut.io.releaseCommit.valid.expect(false.B)
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()
      dut.io.releaseCompletion.valid.expect(false.B)
      dut.io.protocolFault.valid.expect(false.B)

      println("RT_SEMANTIC_MULTILANE {\"schema\":\"ventus_native_multilane_v1\"," +
        "\"case\":\"production_continuation_rounds\"," +
        "\"component\":\"RtProductionCore\",\"original_mask\":3," +
        "\"lane_ids\":[0,1],\"distinct_request_owners\":2," +
        "\"rounds\":[{\"issue_mask\":3,\"aggregate_mask\":3," +
        "\"terminal_mask\":0,\"continuation_mask\":3}," +
        "{\"issue_mask\":3,\"aggregate_mask\":3," +
        "\"terminal_mask\":3,\"continuation_mask\":0}]," +
        "\"final_live_mask\":0,\"final_terminal_mask\":3," +
        "\"release_mask\":3,\"release_commit_before_notify\":true}")
    }
  }

  "two transformed instances reload the world ray between BLAS traversals" in {
    test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
      .withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
      initialize(dut)
      dut.io.memoryRequest.ready.poke(false.B)
      dut.clock.step()

      val fixture = transformedMultiInstanceFixture()
      val immutableInputMask = (BigInt(1) << (0x40 * 8)) - 1
      val immutableInputFingerprint =
        fixture.globalMemory(fixture.pdsAddress) & immutableInputMask
      def issue(destinationVreg: Int, issuePc: Int): Unit = {
        dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
        dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
        dut.io.issueHeader.bits.destinationVreg.poke(destinationVreg.U)
        dut.io.issueHeader.bits.issuePc.poke(issuePc.U)
        dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
        dut.io.issueHeader.valid.poke(true.B)
        dut.io.issueHeader.ready.expect(true.B)
        dut.clock.step()
        dut.io.issueHeader.valid.poke(false.B)
        sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress)
        sendBeat(dut, RtIssueAddressKind.Private, fixture.privateAddress)
      }
      def runBoundary(limit: Int): collection.mutable.ArrayBuffer[ServicedRequest] = {
        val serviced = collection.mutable.ArrayBuffer.empty[ServicedRequest]
        var cycles = 0
        while (!dut.io.traverseWriteback.valid.peek().litToBoolean && cycles < limit) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            serviced += serviceOne(dut, fixture.privateMemory, fixture.globalMemory)
          } else {
            dut.io.protocolFault.valid.expect(false.B)
            dut.clock.step()
          }
          cycles += 1
        }
        assert(dut.io.traverseWriteback.valid.peek().litToBoolean,
          s"transformed multi-instance traversal timed out after $cycles cycles: $serviced")
        serviced
      }
      def acceptWriteback(): Unit = {
        dut.io.traverseWriteback.ready.poke(true.B)
        dut.clock.step()
        dut.io.traverseWriteback.ready.poke(false.B)
        dut.io.resident(0).state.expect(RtResidentState.Active)
        dut.io.resident(0).liveRequestMask.expect(1.U)
      }
      def expectUlp(actualBits: BigInt, expected: Float,
                    maxUlps: Int = 2): Unit = {
        val expectedBits = fp(expected)
        val distance = (actualBits - expectedBits).abs
        assert(distance <= maxUlps,
          s"expected $expected within $maxUlps ULPs, got bits 0x${actualBits.toString(16)}")
      }

      issue(destinationVreg = 20, issuePc = 0x200)
      val first = runBoundary(900)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.AnyHitRequiredReason))
      expectUlp(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x60), 4.0f)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x88) == 0)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x8c) == 10)
      assert(loadDword(fixture.privateMemory, fixture.privateAddress + 0x58) ==
        fixture.nearBlas)
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x48) == fp(0.0f))
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x68) == fp(0.5f))
      assert(first.exists(request => !request.privatePort && !request.write &&
        request.blockAddress == fixture.tlas + 0x100),
        "near instance was not fetched")
      acceptWriteback()

      // Compiler normalized any-hit ignore return: no formal committed hit and
      // no candidate state may become traversal authority.
      for (offset <- 0x60 until 0x80 by 4) {
        storeWord(fixture.globalMemory, fixture.pdsAddress + offset, 0)
      }
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x60, 0)
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x64, 0)

      issue(destinationVreg = 21, issuePc = 0x204)
      val second = runBoundary(1100)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.AnyHitRequiredReason))
      expectUlp(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x60), 6.0f)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x88) == 1)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0x8c) == 20)
      assert(loadDword(fixture.privateMemory, fixture.privateAddress + 0x58) ==
        fixture.farBlas)
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x48) == fp(-8.0f))
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x68) == fp(2.0f))
      val secondInputReads = second.count(request => !request.privatePort &&
        !request.write &&
        request.destinationKind == RtMemDestinationKind.Operand.litValue &&
        request.blockAddress == (fixture.pdsAddress & ~BigInt(0x7f)))
      assert(secondInputReads == 1,
        s"first BLAS return did not reload exactly one original trace input: $secondInputReads")
      assert(second.exists(request => !request.privatePort && !request.write &&
        request.blockAddress == fixture.tlas + 0x180),
        "far instance was not fetched after the ignored near instance")
      acceptWriteback()

      val candidateMetadata = loadWord(
        fixture.globalMemory, fixture.pdsAddress + 0x78)
      val candidateT = loadWord(
        fixture.globalMemory, fixture.pdsAddress + 0x60)
      for (index <- 0 until 24) {
        storeWord(fixture.globalMemory, fixture.pdsAddress + 0xc0 + index * 4,
          loadWord(fixture.globalMemory, fixture.pdsAddress + 0x60 + index * 4))
      }
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0xd8,
        candidateMetadata | (BigInt(1) << 25))
      for (offset <- 0x60 until 0x80 by 4) {
        storeWord(fixture.globalMemory, fixture.pdsAddress + offset, 0)
      }
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x60, 1)
      storeWord(fixture.globalMemory, fixture.pdsAddress + 0x64, candidateT)

      issue(destinationVreg = 22, issuePc = 0x208)
      val terminal = runBoundary(900)
      dut.io.traverseWriteback.bits.result(0).expect(
        RtCompactResult(RtCompactResult.ClosestHitReadyReason))
      val terminalInputReads = terminal.count(request => !request.privatePort &&
        !request.write &&
        request.destinationKind == RtMemDestinationKind.Operand.litValue &&
        request.blockAddress == (fixture.pdsAddress & ~BigInt(0x7f)))
      assert(terminalInputReads == 1,
        s"second BLAS return did not reload exactly one original trace input: $terminalInputReads")
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x40) == fp(0.0f))
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x48) == fp(0.0f))
      assert(loadWord(fixture.privateMemory, fixture.privateAddress + 0x68) == fp(1.0f))
      expectUlp(loadWord(fixture.privateMemory, fixture.privateAddress + 0x34), 6.0f)
      expectUlp(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xc0), 6.0f)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xe8) == 1)
      assert(loadWord(fixture.globalMemory, fixture.pdsAddress + 0xec) == 20)

      println("RT_SEMANTIC {\"scenario\":\"multi_instance_nonunit\"," +
        "\"events\":[\"enter:near\",\"candidate:near\",\"ignore:near\"," +
        "\"reload:world_tlas\",\"enter:far\",\"candidate:far\"," +
        "\"accept:far\",\"reload:world_tlas\",\"terminal:hit:far\"]," +
        "\"profile_facts\":{\"near_t\":4.0,\"far_t\":6.0," +
        "\"near_custom_index\":0,\"far_custom_index\":1}}")

      dut.io.traverseWriteback.ready.poke(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.TerminalResident)
      dut.io.protocolFault.valid.expect(false.B)

      assert((fixture.globalMemory(fixture.pdsAddress) & immutableInputMask) ==
        immutableInputFingerprint,
        "multi-instance traversal changed immutable public trace input")
      dut.io.releaseCompletion.ready.poke(false.B)
      dut.io.issueHeader.bits.operation.poke(RtHardOp.Release)
      dut.io.issueHeader.bits.hardwareWarpId.poke(0.U)
      dut.io.issueHeader.bits.destinationVreg.poke(0.U)
      dut.io.issueHeader.bits.issuePc.poke("h20c".U)
      dut.io.issueHeader.bits.activeLaneMask.poke(1.U)
      dut.io.issueHeader.valid.poke(true.B)
      dut.io.issueHeader.ready.expect(true.B)
      dut.clock.step()
      dut.io.issueHeader.valid.poke(false.B)
      sendBeat(dut, RtIssueAddressKind.Pds, fixture.pdsAddress)
      dut.io.releaseCommit.valid.expect(true.B)
      dut.clock.step()
      dut.io.resident(0).state.expect(RtResidentState.Unbound)
      dut.io.releaseCompletion.valid.expect(true.B)
      dut.io.releaseCompletion.ready.poke(true.B)
      dut.clock.step()
      dut.io.releaseCompletion.ready.poke(false.B)
      dut.io.protocolFault.valid.expect(false.B)

      println("RT_FOUNDATION_RESTORE {" +
        "\"schema\":\"ventus_foundation_restore_v1\"," +
        "\"semantic_input_field_groups\":9,\"binding_field_groups\":9," +
        "\"admission_materialize\":1,\"instance_enter_derive\":2," +
        "\"instance_return_rebuild\":2,\"shader_return_resume\":2," +
        "\"multi_instance_reenter\":1,\"original_input_checks\":5," +
        "\"immutable_input_preserved\":true," +
        "\"mutable_hit_and_tmax_preserved\":true," +
        "\"final_resources_quiescent\":true}")
    }
  }
}
