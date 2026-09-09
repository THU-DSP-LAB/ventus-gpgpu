package play.rtcore

import chisel3._
import chisel3.util._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtBankedControlHarness extends Module {
  private val core = RtCoreParams(requestEntryCount = 16, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4)
  private val p = RtRequestControlStoreParams(16, 4, core.widths, 4)
  val io = IO(new Bundle {
    val request = Flipped(Vec(4, Decoupled(UInt(4.W))))
    val bankReady = Input(Vec(4, Bool()))
    val accepted = Output(UInt(4.W))
    val readyMask = Output(Vec(4, UInt(16.W)))
  })
  val arb = Module(new RtBankedControlArbiter(p, 4))
  val store = Module(new RtRequestControlStore(p))
  store.io.write.valid := false.B
  store.io.write.bits := 0.U.asTypeOf(store.io.write.bits)
  for (i <- 0 until 4) {
    arb.io.in(i).valid := io.request(i).valid
    arb.io.in(i).bits := 0.U.asTypeOf(arb.io.in(i).bits)
    arb.io.in(i).bits.requestControlIndex := io.request(i).bits
    arb.io.in(i).bits.control.phase := RtRequestPhase.Ready
    arb.io.in(i).bits.control.target := i.U
    io.request(i).ready := arb.io.in(i).ready
    arb.io.out(i).ready := io.bankReady(i)
    store.io.bankWrite(i).valid := arb.io.out(i).fire
    store.io.bankWrite(i).bits := arb.io.out(i).bits
    store.io.readIndex(i) := 0.U
    io.readyMask(i) := VecInit((0 until 16).map { index =>
      store.io.bankReadyMask(i)(index % 4)(index / 4)
    }).asUInt
  }
  io.accepted := VecInit(arb.io.out.map(_.fire)).asUInt
}

class RtBankedControlArbiterTest extends AnyFreeSpec with ChiselScalatestTester {
  "four different banks commit four targets and their ready projections atomically" in {
    test(new RtBankedControlHarness) { dut =>
      dut.io.bankReady.foreach(_.poke(true.B))
      for (i <- 0 until 4) {
        dut.io.request(i).valid.poke(true.B)
        dut.io.request(i).bits.poke(i.U)
        dut.io.request(i).ready.expect(true.B)
        dut.io.readyMask(i).expect(0.U)
      }
      dut.io.accepted.expect(15.U)
      dut.clock.step()
      dut.io.request.foreach(_.valid.poke(false.B))
      for (i <- 0 until 4) dut.io.readyMask(i).expect((1 << i).U)
    }
  }

  "a blocked or contended bank never blocks independent banks and grants fairly" in {
    test(new RtBankedControlHarness) { dut =>
      dut.io.bankReady.foreach(_.poke(true.B))
      dut.io.bankReady(0).poke(false.B)
      Seq(0, 4, 1, 2).zipWithIndex.foreach { case (index, writer) =>
        dut.io.request(writer).valid.poke(true.B)
        dut.io.request(writer).bits.poke(index.U)
      }
      dut.io.request(0).ready.expect(false.B)
      dut.io.request(1).ready.expect(false.B)
      dut.io.request(2).ready.expect(true.B)
      dut.io.request(3).ready.expect(true.B)
      dut.io.accepted.expect(6.U)
      dut.clock.step()
      dut.io.request(2).valid.poke(false.B)
      dut.io.request(3).valid.poke(false.B)
      dut.io.readyMask(0).expect(0.U)
      dut.io.readyMask(1).expect(0.U)
      dut.io.readyMask(2).expect(2.U)
      dut.io.readyMask(3).expect(4.U)
      dut.io.bankReady(0).poke(true.B)
      val grants = Array(0, 0)
      for (_ <- 0 until 8) {
        for (i <- 0 until 2) if (dut.io.request(i).ready.peek().litToBoolean) grants(i) += 1
        dut.io.accepted.expect(1.U)
        dut.clock.step()
      }
      assert(grants.toSeq == Seq(4, 4))
      dut.io.readyMask(0).expect(1.U)
      dut.io.readyMask(1).expect(16.U)
    }
  }
}
