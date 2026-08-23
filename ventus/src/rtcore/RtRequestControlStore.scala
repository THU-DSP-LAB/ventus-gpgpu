/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3._
import chisel3.util.{Cat, Decoupled, Mux1H, PopCount, PriorityEncoder, Valid, log2Ceil}

case class RtRequestControlStoreParams(
  entryCount: Int,
  readPortCount: Int,
  widths: RtV5BundleWidths,
  bankCount: Int = 4
) {
  require(entryCount > 0)
  require(readPortCount > 0)
  require(bankCount > 1)
  require((bankCount & (bankCount - 1)) == 0, "RT request-control bank count must be a power of two")
  require(entryCount % bankCount == 0, "RT request-control entries must divide evenly across banks")
  require((BigInt(1) << widths.requestIndexBits) >= entryCount)

  val entriesPerBank: Int = entryCount / bankCount
  val bankIndexBits: Int = log2Ceil(bankCount)
  val rowIndexBits: Int = math.max(1, log2Ceil(entriesPerBank))
}

class RtRequestControlStoreWrite(params: RtRequestControlStoreParams) extends Bundle {
  val requestControlIndex = UInt(params.widths.requestIndexBits.W)
  val control = new RtRequestControlEntry(params.widths)
  val commitStateWriteEnable = Bool()
  val commitState = new RtRequestCommitState(params.widths)
}

class RtRequestControlStore(params: RtRequestControlStoreParams) extends Module {
  val io = IO(new Bundle {
    val write = Flipped(Valid(new RtRequestControlStoreWrite(params)))
    val bankWrite = Flipped(Vec(params.bankCount,
      Valid(new RtRequestControlStoreWrite(params))))
    val readIndex = Input(Vec(params.readPortCount, UInt(params.widths.requestIndexBits.W)))
    val controlRead = Output(Vec(params.readPortCount, new RtRequestControlEntry(params.widths)))
    val commitStateRead = Output(Vec(params.readPortCount, new RtRequestCommitState(params.widths)))
    val bankReadyMask = Output(Vec(4, Vec(params.bankCount, UInt(params.entriesPerBank.W))))
    val bankFreeMask = Output(Vec(params.bankCount, UInt(params.entriesPerBank.W)))
    val readyMask = Output(Vec(4, UInt(params.entryCount.W)))
    val freeMask = Output(UInt(params.entryCount.W))
  })

  private val emptyControl = 0.U.asTypeOf(new RtRequestControlEntry(params.widths))
  private val emptyCommitState = 0.U.asTypeOf(new RtRequestCommitState(params.widths))
  private val controlBanks = Seq.fill(params.bankCount)(RegInit(VecInit(
    Seq.fill(params.entriesPerBank)(0.U.asTypeOf(new RtRequestControlEntry(params.widths)))
  )))
  private val commitStateBanks = Seq.fill(params.bankCount)(RegInit(VecInit(
    Seq.fill(params.entriesPerBank)(0.U.asTypeOf(new RtRequestCommitState(params.widths)))
  )))
  private val freeSidecars = RegInit(VecInit(Seq.fill(params.bankCount)(
    ((BigInt(1) << params.entriesPerBank) - 1).U(params.entriesPerBank.W)
  )))
  private val readySidecars = RegInit(VecInit(Seq.fill(4)(VecInit(
    Seq.fill(params.bankCount)(0.U(params.entriesPerBank.W))
  ))))

  private def bankIndex(index: UInt): UInt = index(params.bankIndexBits - 1, 0)

  private def rowIndex(index: UInt): UInt = {
    if (params.entriesPerBank == 1) {
      0.U(params.rowIndexBits.W)
    } else {
      (index >> params.bankIndexBits)(params.rowIndexBits - 1, 0)
    }
  }

  for (port <- 0 until params.readPortCount) {
    val readInRange = io.readIndex(port) < params.entryCount.U
    val selectedBank = bankIndex(io.readIndex(port))
    val selectedRow = rowIndex(io.readIndex(port))
    val bankControl = Mux1H((0 until params.bankCount).map { bank =>
      (selectedBank === bank.U) -> controlBanks(bank)(selectedRow)
    })
    val bankCommitState = Mux1H((0 until params.bankCount).map { bank =>
      (selectedBank === bank.U) -> commitStateBanks(bank)(selectedRow)
    })
    io.controlRead(port) := Mux(readInRange, bankControl, emptyControl)
    io.commitStateRead(port) := Mux(readInRange, bankCommitState, emptyCommitState)
    assert(readInRange, "RT request-control read index is out of range")
  }

  io.bankFreeMask := freeSidecars
  io.bankReadyMask := readySidecars

  val readyProjection = Wire(Vec(4, Vec(params.entryCount, Bool())))
  val freeProjection = Wire(Vec(params.entryCount, Bool()))
  for (entry <- 0 until params.entryCount) {
    val bank = entry % params.bankCount
    val row = entry / params.bankCount
    freeProjection(entry) := freeSidecars(bank)(row)
    for (target <- 0 until 4) {
      readyProjection(target)(entry) := readySidecars(target)(bank)(row)
    }
  }
  io.freeMask := freeProjection.asUInt
  for (target <- 0 until 4) {
    io.readyMask(target) := readyProjection(target).asUInt
  }

  for {
    bank <- 0 until params.bankCount
    row <- 0 until params.entriesPerBank
  } {
    val targetReady = VecInit((0 until 4).map(target => readySidecars(target)(bank)(row)))
    assert(PopCount(targetReady) <= 1.U, "RT request may be projected ready for at most one target")
    assert(!(freeSidecars(bank)(row) && targetReady.asUInt.orR),
      "RT request cannot be both free and target-ready")
  }

  private def validateWrite(write: Valid[RtRequestControlStoreWrite]): Unit = {
    val writeIndex = write.bits.requestControlIndex
    val stack = RtStackControl.unpack(write.bits.control.stackControl)

    when(write.valid) {
      assert(writeIndex < params.entryCount.U, "RT request-control write index is out of range")
      assert(RtRequestPhase.isLegal(write.bits.control.phase), "RT request phase is reserved")
      assert(stack.reservedZero === 0.U, "RT stack-control reserved bits must remain zero")
      assert(stack.stackCount <= 6.U, "RT stack count exceeds the six-slot frontier")
      when(stack.stackCount =/= 0.U) {
        assert(stack.stackTopPtr < 6.U, "RT stack top points outside the six-slot frontier")
      }
      when(stack.currentEntryValid) {
        assert(stack.currentEntrySlot < 6.U, "RT current entry points outside the six-slot frontier")
      }
    }
  }

  private def writeSelectedBank(
    write: Valid[RtRequestControlStoreWrite],
    selectedBank: Int
  ): Unit = {
    val writeIndex = write.bits.requestControlIndex
    val writeBank = bankIndex(writeIndex)
    val writeRow = rowIndex(writeIndex)

    when(write.valid && writeIndex < params.entryCount.U && writeBank === selectedBank.U) {
      controlBanks(selectedBank)(writeRow) := write.bits.control
      freeSidecars(selectedBank) := freeSidecars(selectedBank).bitSet(
        writeRow,
        write.bits.control.phase === RtRequestPhase.Free
      )
      for (target <- 0 until 4) {
        readySidecars(target)(selectedBank) := readySidecars(target)(selectedBank).bitSet(
          writeRow,
          write.bits.control.phase === RtRequestPhase.Ready &&
            write.bits.control.target === target.U(RtTarget.width.W)
        )
      }
      when(write.bits.commitStateWriteEnable) {
        commitStateBanks(selectedBank)(writeRow) := write.bits.commitState
      }
    }
  }

  validateWrite(io.write)
  for (bank <- 0 until params.bankCount) {
    validateWrite(io.bankWrite(bank))
    when(io.bankWrite(bank).valid) {
      assert(bankIndex(io.bankWrite(bank).bits.requestControlIndex) === bank.U,
        "RT bank write was presented to the wrong physical bank")
    }
    val legacySelectsBank = io.write.valid &&
      bankIndex(io.write.bits.requestControlIndex) === bank.U
    assert(!(legacySelectsBank && io.bankWrite(bank).valid),
      "RT request-control bank accepts at most one write per cycle")

    when(io.bankWrite(bank).valid) {
      writeSelectedBank(io.bankWrite(bank), bank)
    }.otherwise {
      val selectedLegacy = Wire(Valid(new RtRequestControlStoreWrite(params)))
      selectedLegacy.valid := legacySelectsBank
      selectedLegacy.bits := io.write.bits
      writeSelectedBank(selectedLegacy, bank)
    }
  }
}

class RtRoundRobinSelector(entryCount: Int, requestIndexBits: Int) extends Module {
  require(entryCount > 0)
  require(requestIndexBits > 0)
  require((BigInt(1) << requestIndexBits) >= entryCount)

  val io = IO(new Bundle {
    val readyMask = Input(UInt(entryCount.W))
    val issue = Decoupled(UInt(requestIndexBits.W))
  })

  private val nextStart = RegInit(0.U(requestIndexBits.W))
  private val selectedFromMask = Wire(UInt(requestIndexBits.W))
  private val holding = RegInit(false.B)
  private val heldIndex = Reg(UInt(requestIndexBits.W))

  if (entryCount == 1) {
    selectedFromMask := 0.U
  } else {
    val rotated = (Cat(io.readyMask, io.readyMask) >> nextStart)(entryCount - 1, 0)
    val offset = PriorityEncoder(rotated)
    val unwrapped = Wire(UInt((requestIndexBits + 1).W))
    unwrapped := nextStart +& offset
    selectedFromMask := Mux(unwrapped >= entryCount.U, unwrapped - entryCount.U, unwrapped)
  }

  io.issue.valid := holding || io.readyMask.orR
  io.issue.bits := Mux(holding, heldIndex, selectedFromMask)

  when(io.issue.fire) {
    holding := false.B
    nextStart := Mux(io.issue.bits === (entryCount - 1).U, 0.U, io.issue.bits + 1.U)
  }.elsewhen(io.issue.valid && !io.issue.ready && !holding) {
    holding := true.B
    heldIndex := selectedFromMask
  }
}
