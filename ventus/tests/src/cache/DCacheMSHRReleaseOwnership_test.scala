package play.cache

import L1Cache.MSHR
import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec

class DCacheMSHRReleaseOwnershipTest extends AnyFreeSpec with ChiselScalatestTester {
  private def clearInputs(dut: MSHR): Unit = {
    dut.io.probe.valid.poke(false.B)
    dut.io.probe.bits.blockAddr.poke(0.U)
    dut.io.missReq.valid.poke(false.B)
    dut.io.missReq.bits.blockAddr.poke(0.U)
    dut.io.missReq.bits.instrId.poke(0.U)
    dut.io.missReq.bits.targetInfo.poke(0.U)
    dut.io.missCached_st1.poke(false.B)
    dut.io.missRspIn.valid.poke(false.B)
    dut.io.missRspIn.bits.instrId.poke(0.U)
    dut.io.missRspOut.ready.poke(true.B)
    dut.io.stage1_ready.poke(true.B)
    dut.io.stage2_ready.poke(true.B)
  }

  private def allocate(
      dut: MSHR,
      blockAddr: Int,
      instrId: Int,
      targetInfo: Int): Unit = {
    dut.io.probe.valid.poke(true.B)
    dut.io.probe.bits.blockAddr.poke(blockAddr.U)
    dut.clock.step()

    dut.io.probe.valid.poke(false.B)
    dut.io.missReq.valid.poke(true.B)
    dut.io.missReq.bits.blockAddr.poke(blockAddr.U)
    dut.io.missReq.bits.instrId.poke(instrId.U)
    dut.io.missReq.bits.targetInfo.poke(targetInfo.U)
    dut.io.missReq.ready.expect(true.B)
    dut.clock.step()
    dut.io.missReq.valid.poke(false.B)
  }

  "a partially accepted lower response keeps its MSHR entry owned across a valid bubble" in {
    test(new MSHR(
      bABits = 8,
      tIWidth = 16,
      InstrIdBits = 2,
      NMshrEntry = 4,
      NMshrSubEntry = 2,
      AsidBits = 1)) { dut =>
      clearInputs(dut)
      dut.clock.step(2)

      // Entry 0 is returning.  A different entry is secondary-full at the
      // same time, reproducing the status coupling which keeps missRspIn.ready
      // low while the returning entry's last target record is drained.
      allocate(dut, blockAddr = 0x12, instrId = 0, targetInfo = 0x101)
      allocate(dut, blockAddr = 0x56, instrId = 1, targetInfo = 0x201)
      allocate(dut, blockAddr = 0x56, instrId = 2, targetInfo = 0x202)

      dut.io.probe.valid.poke(true.B)
      dut.io.probe.bits.blockAddr.poke(0x56.U)
      dut.clock.step()
      dut.io.probe.valid.poke(false.B)
      dut.io.missRspIn.valid.poke(true.B)
      dut.io.missRspIn.bits.instrId.poke(0.U)
      dut.io.missRspIn.ready.expect(false.B)
      dut.clock.step()

      // Model the write-ack bypass in DataCachev2: the queued read response
      // disappears from MSHR input for one cycle even though it has not fired.
      dut.io.missRspIn.valid.poke(false.B)
      dut.io.releasing_stall.expect(true.B)

      // A new primary miss must not reuse the just-drained entry during that
      // bubble.  Reuse would pair the old line data with this new targetInfo.
      dut.io.probe.valid.poke(true.B)
      dut.io.probe.bits.blockAddr.poke(0x34.U)
      dut.clock.step()
      dut.io.probe.valid.poke(false.B)
      dut.io.missReq.valid.poke(true.B)
      dut.io.missReq.bits.blockAddr.poke(0x34.U)
      dut.io.missReq.bits.instrId.poke(2.U)
      dut.io.missReq.bits.targetInfo.poke(0x303.U)
      dut.io.missReq.ready.expect(false.B)
    }
  }

  "a single-target response which fires immediately does not leave stale release ownership" in {
    test(new MSHR(
      bABits = 8,
      tIWidth = 16,
      InstrIdBits = 2,
      NMshrEntry = 4,
      NMshrSubEntry = 2,
      AsidBits = 1)) { dut =>
      clearInputs(dut)
      dut.clock.step(2)

      allocate(dut, blockAddr = 0x12, instrId = 0, targetInfo = 0x101)

      dut.io.missRspIn.valid.poke(true.B)
      dut.io.missRspIn.bits.instrId.poke(0.U)
      dut.io.missRspIn.ready.expect(true.B)
      dut.clock.step()

      dut.io.missRspIn.valid.poke(false.B)
      dut.io.releasing_stall.expect(false.B)
      dut.io.missReq.ready.expect(true.B)
    }
  }
}
