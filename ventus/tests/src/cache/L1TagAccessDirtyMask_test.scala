package play.cache

import L1Cache._
import chisel3._
import chisel3.util._
import chiseltest._
import config.config.Parameters
import mmu.SV32.asidLen
import org.scalatest.freespec.AnyFreeSpec
import top.parameters._

class L1TagAccessDirtyMaskHarness(implicit p: Parameters) extends Module {
  val io = IO(new Bundle {
    val probeValid = Input(Bool())
    val probeSet = Input(UInt(dcache_SetIdxBits.W))
    val probeTag = Input(UInt(dcache_TagBits.W))
    val probeReady = Output(Bool())
    val st1Ready = Input(Bool())
    val coreSt1Valid = Input(Bool())
    val storeActive = Input(Bool())
    val storeWord = Input(UInt(dcache_BlockOffsetBits.W))

    val allocateValid = Input(Bool())
    val allocateSet = Input(UInt(dcache_SetIdxBits.W))
    val allocateTag = Input(UInt(dcache_TagBits.W))
    val allocateCommit = Input(Bool())

    val hit = Output(Bool())
    val hitWaymask = Output(UInt(dcache_NWays.W))
    val hasDirty = Output(Bool())
    val dirtySet = Output(UInt(dcache_SetIdxBits.W))
    val dirtyMask = Output(UInt((dcache_BlockWords * BytesOfWord).W))
  })

  val tag = Module(new L1TagAccess(
    set = dcache_NSets,
    way = dcache_NWays,
    tagBits = dcache_TagBits,
    AsidBits = asidLen,
    readOnly = false
  ))

  tag.io.probeRead.valid := io.probeValid
  tag.io.probeRead.bits.setIdx := io.probeSet
  io.probeReady := tag.io.probeRead.ready
  tag.io.tagFromCore_st1 := io.probeTag
  tag.io.probeIsWrite_st1.get := true.B
  tag.io.probeIsUncache_st1 := false.B
  tag.io.tagready_st1 := io.st1Ready
  tag.io.coreReq_st1_valid := io.coreSt1Valid

  tag.io.perLaneAddr_st1.foreach { lane =>
    lane.activeMask := false.B
    lane.blockOffset := 0.U
    lane.wordOffset1H := 0.U
  }
  tag.io.perLaneAddr_st1.head.activeMask := io.storeActive
  tag.io.perLaneAddr_st1.head.blockOffset := io.storeWord
  tag.io.perLaneAddr_st1.head.wordOffset1H := "hf".U

  tag.io.allocateWrite.valid := io.allocateValid
  tag.io.allocateWrite.bits.setIdx := io.allocateSet
  tag.io.allocateWriteData_st1 := io.allocateTag
  tag.io.allocateWriteTagSRAMWValid_st1 := io.allocateCommit

  tag.io.flushChoosen.get := false.B
  tag.io.flushPutFire.get := false.B
  tag.io.flushClrSetIdx.get := 0.U
  tag.io.flushClrWayMask.get := 1.U
  tag.io.invalidateAll := false.B

  io.hit := tag.io.hitStatus_st1.hit
  io.hitWaymask := tag.io.hitStatus_st1.waymask
  io.hasDirty := tag.io.hasDirty_st0.get
  io.dirtySet := tag.io.dirtySetIdx_st0.get
  io.dirtyMask := tag.io.dirtyMask_st1
}

class L1TagAccessDirtyMaskTest extends AnyFreeSpec with ChiselScalatestTester {
  implicit val p: Parameters = (new MyConfig).toInstance

  private def initialize(dut: L1TagAccessDirtyMaskHarness): Unit = {
    dut.io.probeValid.poke(false.B)
    dut.io.probeSet.poke(0.U)
    dut.io.probeTag.poke(0.U)
    dut.io.st1Ready.poke(true.B)
    dut.io.coreSt1Valid.poke(false.B)
    dut.io.storeActive.poke(false.B)
    dut.io.storeWord.poke(0.U)
    dut.io.allocateValid.poke(false.B)
    dut.io.allocateSet.poke(0.U)
    dut.io.allocateTag.poke(0.U)
    dut.io.allocateCommit.poke(false.B)

    dut.reset.poke(true.B)
    dut.clock.step(2)
    dut.reset.poke(false.B)
    // dirtyMaskAccess clears one set per cycle after reset deassertion.
    dut.clock.step(dcache_NSets + 2)
  }

  private def allocate(
    dut: L1TagAccessDirtyMaskHarness,
    set: Int,
    tag: Int
  ): Unit = {
    dut.io.allocateSet.poke(set.U)
    dut.io.allocateTag.poke(tag.U)
    dut.io.allocateValid.poke(true.B)
    dut.clock.step()
    dut.io.allocateValid.poke(false.B)
    dut.io.allocateCommit.poke(true.B)
    dut.clock.step()
    dut.io.allocateCommit.poke(false.B)
    dut.clock.step()
  }

  private def committedStore(
    dut: L1TagAccessDirtyMaskHarness,
    set: Int,
    tag: Int,
    word: Int
  ): Unit = {
    dut.io.probeSet.poke(set.U)
    dut.io.probeTag.poke(tag.U)
    dut.io.probeValid.poke(true.B)
    dut.io.st1Ready.poke(true.B)
    dut.io.coreSt1Valid.poke(false.B)
    dut.io.storeActive.poke(true.B)
    dut.io.storeWord.poke(word.U)
    dut.io.probeReady.expect(true.B)
    dut.clock.step()

    dut.io.probeValid.poke(false.B)
    dut.io.coreSt1Valid.poke(true.B)
    dut.io.hit.expect(true.B)
    dut.clock.step()
    dut.io.coreSt1Valid.poke(false.B)
    dut.io.storeActive.poke(false.B)
    dut.clock.step(2)
  }

  "a held write hit keeps its dirty-mask identity and accumulated bytes" in {
    test(new L1TagAccessDirtyMaskHarness) { dut =>
      initialize(dut)

      val residentSet = 3
      val unrelatedSet = 4
      val residentTag = 0x15
      val oldWord = 8
      val newWord = 24
      val oldMask = BigInt(0xf) << (oldWord * BytesOfWord)
      val newMask = BigInt(0xf) << (newWord * BytesOfWord)

      allocate(dut, residentSet, residentTag)
      committedStore(dut, residentSet, residentTag, oldWord)

      // Admit a second store, then hold it in st1 long enough for unrelated
      // allocation traffic to move the live SRAM read address away from the
      // resident request.  The eventual store commit must still update the
      // resident set/way and must retain the older dirty bytes.
      dut.io.probeSet.poke(residentSet.U)
      dut.io.probeTag.poke(residentTag.U)
      dut.io.probeValid.poke(true.B)
      dut.io.st1Ready.poke(false.B)
      dut.io.coreSt1Valid.poke(false.B)
      dut.io.storeActive.poke(true.B)
      dut.io.storeWord.poke(newWord.U)
      dut.io.probeReady.expect(true.B)
      dut.clock.step()

      dut.io.probeValid.poke(false.B)
      dut.io.hit.expect(true.B)
      // Capture the held hit without allowing its store to commit yet.
      dut.clock.step()

      // Steal the tag/dirty-mask SRAM read ports with another set while the
      // original hit remains held.
      dut.io.probeSet.poke(unrelatedSet.U)
      dut.io.allocateSet.poke(unrelatedSet.U)
      dut.io.allocateTag.poke(0x2a.U)
      dut.io.allocateValid.poke(true.B)
      dut.clock.step()
      dut.io.allocateValid.poke(false.B)

      // Release exactly one committed store.  Data and line-dirty ownership
      // already use the held identity; the byte dirty mask must do the same.
      dut.io.coreSt1Valid.poke(true.B)
      dut.io.st1Ready.poke(true.B)
      dut.io.hit.expect(true.B)
      dut.clock.step()
      dut.io.coreSt1Valid.poke(false.B)
      dut.io.storeActive.poke(false.B)

      // The background dirty scan reads the resident line's byte mask.
      dut.clock.step(3)
      dut.io.hasDirty.expect(true.B)
      dut.io.dirtySet.expect(residentSet.U)
      dut.io.dirtyMask.expect((oldMask | newMask).U)
    }
  }
}
