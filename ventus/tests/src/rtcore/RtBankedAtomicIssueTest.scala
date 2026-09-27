package play.rtcore

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

/** Production scheduler/Control/collector join, without arithmetic or a memory model. */
class RtBankedAtomicIssueHarness extends Module {
  val core = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4)
  val targets = RtTargetSchedulerSetParams(core, 1, 1, 1, 1)
  val p = RtRequestControlStoreParams(8, 8, core.widths, 4)
  val io = IO(new Bundle {
    val seed = Input(Bool())
    val bankReady = Input(Vec(4, Bool()))
    val ingressCredit = Input(Vec(4, Bool()))
    val commits = Output(UInt(4.W))
    val initialReads = Output(UInt(4.W))
    val control = Output(Vec(4, new RtRequestControlEntry(core.widths)))
    val status = Output(Vec(4, new RtOperationSlotCommon(core.widths)))
    val memoryRequest = Decoupled(new RtMemReq128(core, 2))
  })
  val store = Module(new RtRequestControlStore(p))
  val arb = Module(new RtBankedControlArbiter(p, 4))
  val sched = Module(new RtTargetSchedulerSet(targets))
  val fetch = Module(new RtOperandFetch(targets, 2))
  sched.io.bankReadyMask := store.io.bankReadyMask
  store.io.write.valid := false.B
  store.io.write.bits := 0.U.asTypeOf(store.io.write.bits)
  val reservations = Seq(fetch.io.nodeReservation, fetch.io.primitiveReservation,
    fetch.io.instanceReservation, fetch.io.frontierReservation)
  val indices = Seq(sched.io.nodeReservedSlotIndex, sched.io.primitiveReservedSlotIndex,
    sched.io.instanceReservedSlotIndex, sched.io.frontierReservedSlotIndex)
  val statuses = Seq(sched.io.nodeSlotStatus, sched.io.primitiveSlotStatus,
    sched.io.instanceSlotStatus, sched.io.frontierSlotStatus)
  fetch.io.nodeStatus := sched.io.nodeSlotStatus
  fetch.io.primitiveStatus := sched.io.primitiveSlotStatus
  fetch.io.instanceStatus := sched.io.instanceSlotStatus
  fetch.io.frontierStatus := sched.io.frontierSlotStatus
  sched.io.nodeProgress <> fetch.io.nodeProgress
  sched.io.primitiveProgress <> fetch.io.primitiveProgress
  sched.io.instanceProgress <> fetch.io.instanceProgress
  sched.io.frontierProgress <> fetch.io.frontierProgress
  fetch.io.nodeUnitIssue <> sched.io.nodeUnitIssue
  fetch.io.primitiveUnitIssue <> sched.io.primitiveUnitIssue
  fetch.io.instanceUnitIssue <> sched.io.instanceUnitIssue
  fetch.io.frontierUnitIssue <> sched.io.frontierUnitIssue
  Seq(sched.io.nodePromotion, sched.io.primitivePromotion,
    sched.io.instancePromotion, sched.io.frontierPromotion,
    sched.io.nodeFaultResult, sched.io.primitiveFaultResult,
    sched.io.instanceFaultResult, sched.io.frontierFaultResult).foreach(_.ready := false.B)
  Seq(fetch.io.nodeOperand, fetch.io.primitiveOperand,
    fetch.io.instanceOperand, fetch.io.frontierOperand).foreach(_.ready := false.B)
  fetch.io.protocolFault.ready := false.B
  fetch.io.memoryResponse.valid := false.B
  fetch.io.memoryResponse.bits := 0.U.asTypeOf(fetch.io.memoryResponse.bits)
  io.memoryRequest <> fetch.io.memoryRequest
  for (t <- 0 until 4) {
    store.io.readIndex(t) := sched.io.requestReadIndex(t)
    store.io.readIndex(4 + t) := t.U
    io.control(t) := store.io.controlRead(4 + t)
    io.status(t) := statuses(t)(0)
    sched.io.requestControl(t) := store.io.controlRead(t)
    val read = fetch.io.initialPrivateRead(t)
    val credit = read.ready && io.ingressCredit(t)
    arb.io.in(t).valid := sched.io.stateWrite(t).valid && credit && !io.seed
    arb.io.in(t).bits := 0.U.asTypeOf(arb.io.in(t).bits)
    arb.io.in(t).bits.requestControlIndex := sched.io.stateWrite(t).bits.requestControlIndex
    arb.io.in(t).bits.control := sched.io.stateWrite(t).bits.control
    sched.io.stateWrite(t).ready := arb.io.in(t).ready && credit && !io.seed
    read.valid := sched.io.stateWrite(t).fire
    read.bits.blockAddress := sched.io.stateWrite(t).bits.control.privateSlotAddress
    read.bits.ownerRequestIndex := sched.io.stateWrite(t).bits.requestControlIndex
    read.bits.destinationIndex := indices(t)
    read.bits.fragmentValid := targets.privateRequiredMasks(t).U
    reservations(t).valid := sched.io.stateWrite(t).fire
    reservations(t).bits.slotIndex := indices(t)
    reservations(t).bits.ownerRequestIndex := sched.io.stateWrite(t).bits.requestControlIndex
    reservations(t).bits.context.stackControl := sched.io.stateWrite(t).bits.control.stackControl
    reservations(t).bits.context.frontierSlotClass :=
      sched.io.stateWrite(t).bits.control.frontierSlotClass
    reservations(t).bits.context.pdsAddress := 0.U
    arb.io.out(t).ready := io.bankReady(t) && !io.seed
    store.io.bankWrite(t).valid := io.seed || (arb.io.out(t).valid && io.bankReady(t))
    store.io.bankWrite(t).bits := arb.io.out(t).bits
    when(io.seed) {
      store.io.bankWrite(t).bits := 0.U.asTypeOf(store.io.bankWrite(t).bits)
      store.io.bankWrite(t).bits.requestControlIndex := t.U
      store.io.bankWrite(t).bits.control.phase := RtRequestPhase.Ready
      store.io.bankWrite(t).bits.control.target := t.U
      store.io.bankWrite(t).bits.control.privateSlotAddress := (0x1000 + t * 128).U
      store.io.bankWrite(t).bits.control.stackControl := (if (t == 3) 0 else 1).U
    }
    assert(read.fire === reservations(t).valid)
    assert(read.fire === arb.io.in(t).fire)
  }
  io.commits := VecInit(arb.io.out.map(_.fire)).asUInt
  io.initialReads := VecInit(fetch.io.initialPrivateRead.map(_.fire)).asUInt
}

class RtBankedAtomicIssueTest extends AnyFreeSpec with ChiselScalatestTester {
  for (blocked <- Seq(false, true)) {
    s"four targets atomically pop, reserve and enqueue initial reads (backpressure=$blocked)" in {
      test(new RtBankedAtomicIssueHarness) { dut =>
        dut.io.seed.poke(true.B)
        dut.io.bankReady.foreach(_.poke(true.B))
        dut.io.ingressCredit.foreach(_.poke(true.B))
        dut.io.memoryRequest.ready.poke(false.B)
        dut.clock.step()
        dut.io.seed.poke(false.B)
        if (blocked) {
          dut.io.bankReady(0).poke(false.B)
          dut.io.ingressCredit(1).poke(false.B)
        }
        val first = if (blocked) 12 else 15
        // Selection and Control proposal are private preparation, not issue.
        for (_ <- 0 until 2) {
          dut.io.commits.expect(0.U)
          dut.io.initialReads.expect(0.U)
          for (t <- 0 until 4) {
            dut.io.control(t).phase.expect(RtRequestPhase.Ready)
            dut.io.status(t).state.expect(RtOperationSlotState.Free)
          }
          dut.clock.step()
        }
        dut.io.commits.expect(first.U)
        dut.io.initialReads.expect(first.U)
        dut.clock.step()
        for (t <- 0 until 4) {
          val issued = !blocked || t >= 2
          dut.io.control(t).phase.expect(
            if (issued) RtRequestPhase.OperandWait else RtRequestPhase.Ready)
          dut.io.control(t).stackControl.expect(
            (if (t == 3) 0 else if (issued) 512 else 1).U)
          dut.io.status(t).privateIssuedMask.expect(
            (if (issued) Seq(7, 15, 15, 3)(t) else 0).U)
        }
        if (blocked) {
          dut.clock.step(3)
          dut.io.commits.expect(0.U)
          dut.io.control(0).stackControl.expect(1.U)
          dut.io.control(1).stackControl.expect(1.U)
          dut.io.bankReady(0).poke(true.B)
          dut.io.ingressCredit(1).poke(true.B)
          dut.io.commits.expect(3.U)
          dut.io.initialReads.expect(3.U)
          dut.clock.step()
        }
        dut.io.commits.expect(0.U)
        val owners = scala.collection.mutable.Set.empty[Int]
        dut.io.memoryRequest.ready.poke(true.B)
        for (_ <- 0 until 12) {
          if (dut.io.memoryRequest.valid.peek().litToBoolean) {
            val owner = dut.io.memoryRequest.bits.ownerRequestIndex.peek().litValue.toInt
            assert(!owners(owner), "initial request duplicated")
            owners += owner
            dut.io.memoryRequest.bits.operandRole.expect(RtMemOperandRole.RayState)
            dut.io.memoryRequest.bits.blockAddress.expect((0x1000 + owner * 128).U)
          }
          dut.clock.step()
        }
        assert(owners == Set(0, 1, 2, 3))
      }
    }
  }
}
