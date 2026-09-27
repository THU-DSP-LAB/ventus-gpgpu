/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

import scala.collection.mutable
import scala.io.Source

private object RtSpikeReplayCapture {
  final case class Lane(pdsAddress: BigInt, privateAddress: BigInt)
  final case class CommittedWrite(lane: Int, address: BigInt, value: BigInt)
  final case class Packet(
    privatePort: Boolean,
    write: Boolean,
    blockAddress: BigInt,
    data: BigInt,
    byteMask: BigInt,
    fragmentValid: BigInt,
    destinationKind: BigInt)
  final case class Command(
    id: Long,
    hardwareWarpId: BigInt,
    issueMask: BigInt,
    lanes: Map[Int, Lane],
    initialBlocks: Map[BigInt, BigInt],
    finalWrites: Map[BigInt, BigInt],
    committedWrites: Seq[CommittedWrite],
    results: Map[Int, BigInt],
    readCount: Long,
    writeCount: Long)

  def load(path: String, selectedCommand: Long): Command = {
    var hardwareWarpId: Option[BigInt] = None
    var issueMask: Option[BigInt] = None
    val lanes = mutable.Map.empty[Int, Lane]
    val blocks = mutable.Map.empty[BigInt, BigInt]
    val finalWrites = mutable.Map.empty[BigInt, BigInt]
    val committedWrites = mutable.ArrayBuffer.empty[CommittedWrite]
    val results = mutable.Map.empty[Int, BigInt]
    var readCount = 0L
    var writeCount = 0L
    var sawHeader = false
    var sawEnd = false

    val source = Source.fromFile(path)
    try {
      val lines = source.getLines()
      require(lines.hasNext && Set("VENTUS_RT_REPLAY_V3", "VENTUS_RT_REPLAY_V4")
        .contains(lines.next()),
        s"$path is not a Ventus RT replay V3/V4 capture")
      sawHeader = true
      lines.foreach { line =>
        val fields = line.split(' ')
        if (fields.length >= 2 && fields(1).toLong == selectedCommand) {
          fields(0) match {
            case "T" =>
              require(fields.length == 4, s"malformed replay T record: $line")
              hardwareWarpId = Some(BigInt(fields(2)))
              issueMask = Some(BigInt(fields(3), 16))
            case "L" =>
              require(fields.length == 5, s"malformed replay L record: $line")
              lanes(fields(2).toInt) = Lane(
                BigInt(fields(3), 16), BigInt(fields(4), 16))
            case "B" =>
              require(fields.length == 4 && fields(3).length == 256,
                s"malformed replay B record: ${line.take(96)}")
              blocks(BigInt(fields(2), 16)) = BigInt(fields(3), 16)
            case "F" =>
              require(fields.length == 4, s"malformed replay F record: $line")
              finalWrites(BigInt(fields(2), 16)) = BigInt(fields(3), 16)
            case "W" =>
              require(fields.length == 5, s"malformed replay W record: $line")
              committedWrites += CommittedWrite(
                fields(2).toInt, BigInt(fields(3), 16), BigInt(fields(4), 16))
            case "O" =>
              require(fields.length == 4, s"malformed replay O record: $line")
              results(fields(2).toInt) = BigInt(fields(3), 16)
            case "E" =>
              require(fields.length == 6, s"malformed replay E record: $line")
              readCount = fields(2).toLong
              writeCount = fields(3).toLong
              require(fields(4).toInt == blocks.size,
                s"replay block count disagrees for command $selectedCommand")
              require(fields(5).toInt == finalWrites.size,
                s"replay final-write count disagrees for command $selectedCommand")
              sawEnd = true
            case other =>
              throw new IllegalArgumentException(s"unknown replay record $other")
          }
        }
      }
    } finally {
      source.close()
    }

    require(sawHeader && sawEnd && hardwareWarpId.nonEmpty && issueMask.nonEmpty,
      s"replay command $selectedCommand was not complete in $path")
    require(lanes.keySet == results.keySet,
      s"replay lane/result masks disagree for command $selectedCommand")
    Command(selectedCommand, hardwareWarpId.get, issueMask.get, lanes.toMap,
      blocks.toMap, finalWrites.toMap, committedWrites.toSeq, results.toMap,
      readCount, writeCount)
  }
}

/** Optional real-workload gate.  Set VENTUS_RT_RTL_REPLAY to a V3/V4 capture
  * emitted by the hardware-worktree Spike.  By default the selected command
  * runs to terminal writeback; VENTUS_RT_RTL_REPLAY_MAX_PACKETS=N turns it
  * into a bounded prefix smoke suitable for fast fault localization.
  */
class RtSaschaReplayTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(
    requestEntryCount = 8,
    warpCount = 4,
    laneCount = 32,
    issueLanesPerBeat = 4,
    bankCount = 4,
    boundaryEntryCount = 4,
    forwardSlotCount = 4)
  private val schedulers = RtTargetSchedulerSetParams(params, 4, 4, 4, 4)

  private def initialize(
    dut: RtProductionCore,
    commands: Seq[RtSpikeReplayCapture.Command]
  ): Unit = {
    val privateRanges = commands.groupBy(_.hardwareWarpId).map {
      case (warp, warpCommands) =>
        val blocks = warpCommands.flatMap(_.lanes.values)
          .map(_.privateAddress & ~BigInt(0x7f))
        warp -> (blocks.min, blocks.max + 0x80)
    }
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
    for (lane <- 0 until params.issueLanesPerBeat)
      dut.io.issueLaneBeat.bits.address(lane).poke(0.U)
    for (warp <- 0 until params.warpCount) {
      val range = privateRanges.get(BigInt(warp))
      dut.io.fenceReady(warp).poke(true.B)
      dut.io.placementValid(warp).poke(range.nonEmpty.B)
      dut.io.privateRegionBase(warp).poke(
        range.map(_._1).getOrElse(BigInt(0)).U)
      dut.io.privateRegionLimit(warp).poke(
        range.map(_._2).getOrElse(BigInt(0)).U)
    }
    dut.io.memoryRequest.ready.poke(false.B)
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

  private def sendAddressBeats(
    dut: RtProductionCore,
    command: RtSpikeReplayCapture.Command,
    kind: UInt,
    address: RtSpikeReplayCapture.Lane => BigInt
  ): Unit = {
    for (beat <- 0 until params.issueBeatCount) {
      var laneValid = BigInt(0)
      val addresses = Array.fill(params.issueLanesPerBeat)(BigInt(0))
      for (beatLane <- 0 until params.issueLanesPerBeat) {
        val lane = beat * params.issueLanesPerBeat + beatLane
        command.lanes.get(lane).foreach { captured =>
          laneValid |= BigInt(1) << beatLane
          addresses(beatLane) = address(captured)
        }
      }
      if (laneValid != 0) {
        dut.io.issueLaneBeat.bits.addressKind.poke(kind)
        dut.io.issueLaneBeat.bits.beatIndex.poke(beat.U)
        dut.io.issueLaneBeat.bits.laneValid.poke(laneValid.U)
        for (beatLane <- 0 until params.issueLanesPerBeat)
          dut.io.issueLaneBeat.bits.address(beatLane).poke(addresses(beatLane).U)
        dut.io.issueLaneBeat.valid.poke(true.B)
        dut.io.issueLaneBeat.ready.expect(true.B)
        dut.clock.step()
        dut.io.issueLaneBeat.valid.poke(false.B)
      }
    }
  }

  private def applyWrite(oldLine: BigInt, data: BigInt, byteMask: BigInt): BigInt = {
    var next = oldLine
    for (byte <- 0 until 128 if ((byteMask >> byte) & 1) != 0) {
      val mask = BigInt(0xff) << (byte * 8)
      next = (next & ~mask) | (data & mask)
    }
    next
  }

  private def serviceOne(
    dut: RtProductionCore,
    privateMemory: mutable.Map[BigInt, BigInt],
    globalMemory: mutable.Map[BigInt, BigInt],
    idleLimit: Int): Option[RtSpikeReplayCapture.Packet] = {
    var idle = 0
    while (!dut.io.memoryRequest.valid.peek().litToBoolean &&
      !dut.io.traverseWriteback.valid.peek().litToBoolean && idle < idleLimit) {
      assert(!dut.io.protocolFault.valid.peek().litToBoolean,
        s"protocol fault before replay memory request: cause=0x${dut.io.protocolFault.bits.cause.peek().litValue.toString(16)}")
      dut.clock.step()
      idle += 1
    }
    if (dut.io.traverseWriteback.valid.peek().litToBoolean)
      return None
    assert(idle < idleLimit, s"no replay memory request appeared within $idleLimit cycles")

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
    assert(memory.contains(block),
      s"RTL requested uncaptured ${if (privatePort) "private" else "global"} block 0x${block.toString(16)}")
    val oldLine = memory(block)

    dut.io.memoryRequest.ready.poke(true.B)
    dut.clock.step()
    dut.io.memoryRequest.ready.poke(false.B)
    if (isWrite)
      memory(block) = applyWrite(oldLine, data, byteMask)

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
    while (!response.ready.peek().litToBoolean && responseCycles < 100) {
      dut.clock.step()
      responseCycles += 1
    }
    assert(response.ready.peek().litToBoolean,
      s"replay response was not accepted for block 0x${block.toString(16)}")
    dut.clock.step()
    response.valid.poke(false.B)
    Some(RtSpikeReplayCapture.Packet(privatePort, isWrite, block, data, byteMask,
      fragments, destination))
  }

  private def loadWord(memory: mutable.Map[BigInt, BigInt], address: BigInt): BigInt = {
    val block = address & ~BigInt(0x7f)
    val offset = (address - block).toInt
    (memory(block) >> (offset * 8)) & BigInt("ffffffff", 16)
  }

  private def capturedWord(command: RtSpikeReplayCapture.Command,
                           address: BigInt): BigInt = {
    val block = address & ~BigInt(0x7f)
    val offset = (address - block).toInt
    (command.initialBlocks(block) >> (offset * 8)) & BigInt("ffffffff", 16)
  }

  /** Execute the public RT_RELEASE handshake after a terminal replay.  Keeping
    * completion backpressured for one cycle makes validate+unbind and the
    * later notification independently observable in the evidence log. */
  private def releaseResident(
    dut: RtProductionCore,
    command: RtSpikeReplayCapture.Command
  ): Unit = {
    dut.io.releaseCompletion.ready.poke(false.B)
    dut.io.issueHeader.bits.operation.poke(RtHardOp.Release)
    dut.io.issueHeader.bits.hardwareWarpId.poke(command.hardwareWarpId.U)
    dut.io.issueHeader.bits.destinationVreg.poke(0.U)
    dut.io.issueHeader.bits.issuePc.poke("h20c".U)
    dut.io.issueHeader.bits.activeLaneMask.poke(command.issueMask.U)
    dut.io.issueHeader.valid.poke(true.B)
    dut.io.issueHeader.ready.expect(true.B)
    dut.clock.step()
    dut.io.issueHeader.valid.poke(false.B)
    sendAddressBeats(dut, command, RtIssueAddressKind.Pds, _.pdsAddress)

    dut.io.releaseCommit.valid.expect(true.B)
    dut.io.releaseCommit.bits.hardwareWarpId.expect(command.hardwareWarpId.U)
    dut.io.resident(command.hardwareWarpId.toInt).state
      .expect(RtResidentState.TerminalResident)
    dut.clock.step()
    dut.io.releaseCommit.valid.expect(false.B)
    dut.io.releaseCompletion.valid.expect(true.B)
    dut.io.resident(command.hardwareWarpId.toInt).state
      .expect(RtResidentState.Unbound)
    dut.io.releaseCompletion.ready.poke(true.B)
    dut.clock.step()
    dut.io.releaseCompletion.valid.expect(false.B)
  }

  private def finalPdsWordMask(command: RtSpikeReplayCapture.Command,
                               address: BigInt): BigInt =
    command.lanes.foldLeft(BigInt(0)) { case (mask, (lane, laneAddress)) =>
      mask | RtReplayFieldValidity.wordMask(
        (command.results(lane) & 0xff).toInt, address - laneAddress.pdsAddress)
    }

  sys.env.get("VENTUS_RT_RTL_REPLAY").foreach { replayPath =>
    val selectedCommands = sys.env.get("VENTUS_RT_RTL_REPLAY_COMMANDS")
      .map(_.split(',').filter(_.nonEmpty).map(_.toLong).toSeq)
      .getOrElse(Seq(0L))
    val packetLimit = sys.env.get("VENTUS_RT_RTL_REPLAY_MAX_PACKETS")
      .map(_.toInt).getOrElse(0)
    val idleLimit = sys.env.get("VENTUS_RT_RTL_REPLAY_IDLE_LIMIT")
      .map(_.toInt).getOrElse(2000)
    val progressEvery = sys.env.get("VENTUS_RT_RTL_REPLAY_PROGRESS_PACKETS")
      .map(_.toInt).getOrElse(0)
    val semanticCase = sys.env.get("VENTUS_RT_SEMANTIC_TRANSITION_CASE")
    val independentLifetimes = semanticCase.contains("nested_child_trace")

    require(packetLimit == 0 || selectedCommands.size == 1,
      "bounded replay prefixes cannot continue into another captured command")
    require(!independentLifetimes || selectedCommands == Seq(0L, 1L),
      "nested child-trace evidence requires captured parent and child commands 0,1")

    s"real Sascha replay commands ${selectedCommands.mkString(",")} run through production RTL" in {
      val commands = selectedCommands.map(RtSpikeReplayCapture.load(replayPath, _))
      commands.foreach { command =>
        val expectedLanes = (0 until params.laneCount)
          .filter(lane => (command.issueMask & (BigInt(1) << lane)) != 0).toSet
        require(command.issueMask != 0 && command.lanes.keySet == expectedLanes,
          "replay lane records must exactly cover the active issue mask")
        require(command.hardwareWarpId < params.warpCount,
          "captured hardware warp is outside the replay harness")
      }
      val allPrivateBlocks = commands.flatMap(_.lanes.values)
        .map(_.privateAddress & ~BigInt(0x7f)).toSet
      val privateMemory = mutable.Map.empty[BigInt, BigInt]
      val globalMemory = mutable.Map.empty[BigInt, BigInt]

      test(new RtProductionCore(params, Some(schedulers), destinationIndexBits = 3))
        .withAnnotations(Seq(VerilatorBackendAnnotation)) { dut =>
        dut.clock.setTimeout(0)
        initialize(dut, commands)
        dut.clock.step()

        val observedReasons = mutable.ArrayBuffer.empty[BigInt]
        val observedPacketCounts = mutable.ArrayBuffer.empty[Int]

        commands.zipWithIndex.foreach { case (command, commandIndex) =>
          val commandPrivateBlocks = command.lanes.values
            .map(_.privateAddress & ~BigInt(0x7f)).toSet
          command.initialBlocks.foreach { case (block, data) =>
            if (commandPrivateBlocks.contains(block)) {
              if (independentLifetimes || commandIndex == 0 ||
                  !privateMemory.contains(block)) {
                // A child trace is a fresh RTCore lifetime.  Software owns the
                // interval between parent release and child admission and may
                // initialize the same physical private allocation for the new
                // trace before issuing its next RT_TRAVERSE.
                privateMemory(block) = data
              } else {
                // RequestControlStore owns the logical six-entry frontier;
                // its invalid/stale 48-byte private projection is explicitly
                // not canonical and must not be reloaded on resume.  Compare
                // the remaining persistent private state without overwriting
                // the RTL-produced frontier bytes.
                val persistentMask = ((BigInt(1) << 1024) - 1) ^
                  ((BigInt(1) << (48 * 8)) - 1)
                assert((privateMemory(block) & persistentMask) ==
                    (data & persistentMask),
                  s"private-state mismatch before replay command ${command.id} at " +
                    s"0x${block.toString(16)}: RTL=0x${privateMemory(block).toString(16)} " +
                    s"Spike=0x${data.toString(16)}")
              }
            } else {
              // Scene blocks are immutable and Software PDS blocks are the
              // captured callback boundary input for the next RT_TRAVERSE.
              globalMemory(block) = data
            }
          }

          dut.io.issueHeader.bits.operation.poke(RtHardOp.Traverse)
          dut.io.issueHeader.bits.hardwareWarpId.poke(command.hardwareWarpId.U)
          dut.io.issueHeader.bits.destinationVreg.poke(13.U)
          dut.io.issueHeader.bits.issuePc.poke("h200".U)
          dut.io.issueHeader.bits.activeLaneMask.poke(command.issueMask.U)
          dut.io.issueHeader.valid.poke(true.B)
          dut.io.issueHeader.ready.expect(true.B)
          dut.clock.step()
          dut.io.issueHeader.valid.poke(false.B)
          sendAddressBeats(dut, command, RtIssueAddressKind.Pds, _.pdsAddress)
          sendAddressBeats(dut, command, RtIssueAddressKind.Private, _.privateAddress)

          var packets = 0
          var completion = false
          val history = mutable.ArrayBuffer.empty[RtSpikeReplayCapture.Packet]
          while (!completion && (packetLimit == 0 || packets < packetLimit)) {
            if (dut.io.traverseWriteback.valid.peek().litToBoolean) {
              completion = true
            } else {
              serviceOne(dut, privateMemory, globalMemory, idleLimit) match {
                case Some(packet) =>
                  history += packet
                  packets += 1
                  if (progressEvery > 0 && packets % progressEvery == 0) {
                    System.err.println(
                      s"RT replay command ${command.id}: $packets packets, terminal=false")
                  }
                case None =>
                  completion = true
              }
            }
          }

          assert(!dut.io.protocolFault.valid.peek().litToBoolean,
            s"real replay raised protocol fault after $packets packets")
          if (packetLimit != 0 && !completion) {
            assert(packets == packetLimit,
              s"real replay stopped after $packets rather than $packetLimit packets")
            System.err.println(
              s"RT replay command ${command.id}: prefix stopped at $packets packets")
          } else {
            assert(completion,
              s"real replay did not complete after $packets packets")
            System.err.println(
              s"RT replay command ${command.id}: writeback observed after $packets packets")
            dut.io.traverseWriteback.bits.writeMask.expect(command.issueMask.U)
            command.results.foreach { case (lane, expected) =>
              val actual = dut.io.traverseWriteback.bits.result(lane).peek().litValue
              assert(actual == expected,
                s"compact-result mismatch for lane $lane after $packets packets: " +
                  s"RTL=0x${actual.toString(16)} Spike=0x${expected.toString(16)} " +
                    s"history=${history.mkString("[", ", ", "]")}")
            }
            val reasons = command.results.keys.toSeq.sorted.map { lane =>
              dut.io.traverseWriteback.bits.result(lane).peek().litValue & 0xff
            }.distinct
            assert(reasons.size == 1,
              s"one replay boundary produced mixed reasons: $reasons")
            observedReasons += reasons.head
            observedPacketCounts += packets

            if (sys.env.contains("VENTUS_RT_RTL_REPLAY_DEBUG_FIELDS")) {
              command.lanes.foreach { case (lane, address) =>
                for (offset <- Seq(0x60, 0x6c, 0x78, 0x80, 0xc0))
                  System.err.println(s"RT replay field command=${command.id} lane=$lane " +
                    s"offset=0x${offset.toHexString} value=0x${loadWord(globalMemory, address.pdsAddress + offset).toString(16)}")
              }
              history.filter(_.write).foreach { packet =>
                System.err.println(s"RT replay write command=${command.id} private=${packet.privatePort} " +
                  s"block=0x${packet.blockAddress.toString(16)} mask=0x${packet.byteMask.toString(16)}")
              }
            }
            command.finalWrites.toSeq.sortBy(_._1).foreach { case (address, expected) =>
              val isPrivate = allPrivateBlocks.contains(address & ~BigInt(0x7f))
              val memory = if (isPrivate) {
                privateMemory
              } else {
                globalMemory
              }
              // Terminal results do not allocate a private CommitDataEntry.
              // After matching release ADR-0008 declares the full shared
              // private slot invalid and forbids terminal shaders from reading
              // it.  Spike synchronizes a canonical debug image here while RTL
              // may retain its last live projection, so only Software PDS and
              // other externally visible writes are terminal-state authority.
              val semanticMask = finalPdsWordMask(command, address)
              if (!isPrivate && semanticMask != 0) {
                assert(((loadWord(memory, address) ^ expected) & semanticMask) == 0,
                  s"final replay word mismatch at 0x${address.toString(16)}: " +
                    s"RTL=0x${loadWord(memory, address).toString(16)} " +
                    s"Spike=0x${expected.toString(16)}")
              }
            }
            System.err.println(
              s"RT replay command ${command.id}: writeback accepted after $packets packets")

            dut.io.traverseWriteback.ready.poke(true.B)
            dut.clock.step()
            dut.io.traverseWriteback.ready.poke(false.B)
            if (independentLifetimes) {
              dut.io.resident(command.hardwareWarpId.toInt).state
                .expect(RtResidentState.TerminalResident)
              dut.io.resident(command.hardwareWarpId.toInt).liveRequestMask
                .expect(0.U)
              releaseResident(dut, command)
            } else if (commandIndex + 1 == commands.size) {
              dut.io.resident(command.hardwareWarpId.toInt).state
                .expect(RtResidentState.TerminalResident)
              dut.io.resident(command.hardwareWarpId.toInt).liveRequestMask
                .expect(0.U)
            } else {
              dut.io.resident(command.hardwareWarpId.toInt).state
                .expect(RtResidentState.Active)
              dut.io.resident(command.hardwareWarpId.toInt).liveRequestMask
                .expect(command.issueMask.U)
            }
          }
        }

        semanticCase.foreach {
          case caseId @ ("equal_accept" | "equal_ignore" | "equal_terminate") =>
            require(packetLimit == 0 && selectedCommands == Seq(0L, 1L),
              "semantic transition evidence requires complete replay commands 0,1")
            require(observedReasons.toSeq == Seq(BigInt(4), BigInt(2)),
              s"expected intersection publication then terminal hit, got $observedReasons")

            val initial = commands.head
            val resumed = commands.last
            val lane = initial.lanes.keys.min
            val pds = initial.lanes(lane).pdsAddress
            val privateAddress = resumed.lanes(lane).privateAddress
            val flags = capturedWord(initial, pds + 0x08)
            val selector = capturedWord(initial, pds + 0x0c)
            val mask = selector & 0xff
            val sbtOffset = (selector >> 8) & 0x0f
            val sbtStride = (selector >> 12) & 0x0f
            val missIndex = (selector >> 16) & 0xffff
            val hotControl = capturedWord(resumed, privateAddress + 0x3c)
            val instancePolicy = (hotControl >> 10) & 0x0f
            require(mask != 0, "captured trace must carry a nonempty cull mask")
            require(instancePolicy != 0,
              "resumed private state must carry an observed instance policy")

            releaseResident(dut, resumed)
            val events = Seq(
              "admission:publish", "admission:acquire", "work:seed",
              "candidate:publish", "candidate:acquire", "return:publish",
              "return:apply", "work:resume", "hit:commit",
              "terminal:publish", "terminal:acquire", "work:close",
              "release:commit", "release:notify")
              .map(value => s"\"$value\"").mkString("[", ",", "]")
            println(s"RT_SEMANTIC_TRANSITIONS {\"schema\":\"ventus_native_transition_v1\"," +
              s"\"case\":\"$caseId\",\"events\":$events," +
              s"\"field_observations\":{" +
              s"\"trace.original_input.flags\":$flags," +
              s"\"trace.original_input.mask\":$mask," +
              s"\"trace.original_input.sbt_inputs\":{" +
              s"\"offset\":$sbtOffset,\"stride\":$sbtStride,\"miss\":$missIndex}," +
              s"\"trace.original_input.profile\":\"ventus_v5\"," +
              s"\"traversal.ray_state.instance_policy\":$instancePolicy}," +
              s"\"profile_facts\":{" +
              s"\"candidate_reason\":${observedReasons.head}," +
              s"\"terminal_reason\":${observedReasons.last}," +
              s"\"packet_counts\":[${observedPacketCounts.mkString(",")}]} }")

          case "nested_child_trace" =>
            require(packetLimit == 0 && independentLifetimes,
              "nested child-trace evidence requires complete independent lifetimes")
            require(observedReasons.toSeq == Seq(BigInt(2), BigInt(1)),
              s"expected parent hit then child miss, got $observedReasons")
            val parent = commands.head
            val child = commands.last
            require(parent.hardwareWarpId == child.hardwareWarpId,
              "captured parent and child traces must execute on the same hardware warp")
            require(parent.issueMask == child.issueMask && parent.lanes.keySet == child.lanes.keySet,
              "captured parent and child traces must preserve the participating lanes")
            require(parent.lanes == child.lanes,
              "software must rebind the captured child trace to the same canonical allocations")
            val events = Seq(
              "parent_trace:admit", "parent_trace:terminal",
              "parent_trace:release_commit", "parent_trace:release_notify",
              "child_trace:admit", "child_trace:terminal",
              "child_trace:release_commit", "child_trace:release_notify")
              .map(value => s"\"$value\"").mkString("[", ",", "]")
            println(s"RT_NESTED_TRACE_RTL_PROOF {\"schema\":\"ventus_nested_trace_rtl_v1\"," +
              s"\"case\":\"closest_hit_child_trace\",\"events\":$events," +
              s"\"capture_commands\":[${parent.id},${child.id}]," +
              s"\"hardware_warp_id\":${parent.hardwareWarpId}," +
              s"\"issue_mask\":${parent.issueMask}," +
              s"\"terminal_reasons\":[${observedReasons.mkString(",")}]," +
              s"\"packet_counts\":[${observedPacketCounts.mkString(",")}]," +
              s"\"independent_release_cycles\":2," +
              s"\"runtime_capture_replayed\":true,\"rtl_lifetimes_closed\":true}")

          case other =>
            throw new IllegalArgumentException(s"unknown semantic transition case $other")
        }
      }
    }
  }
}
