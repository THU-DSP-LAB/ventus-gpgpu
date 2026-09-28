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
  /** Narrow QUEUED -> EXECUTING mutation. All row and commit fields survive. */
  val executeOnly = Bool()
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
    RtSemanticAuditScaffold.check(readInRange, "RT request-control read index is out of range")
  }

  io.bankFreeMask := freeSidecars
  io.bankReadyMask := readySidecars

  val freeProjection = Wire(Vec(params.entryCount, Bool()))
  for (entry <- 0 until params.entryCount) {
    val bank = entry % params.bankCount
    val row = entry / params.bankCount
    freeProjection(entry) := freeSidecars(bank)(row)
  }
  io.freeMask := freeProjection.asUInt

  for {
    bank <- 0 until params.bankCount
    row <- 0 until params.entriesPerBank
  } {
    val targetReady = VecInit((0 until 4).map(target => readySidecars(target)(bank)(row)))
    RtSemanticAuditScaffold.check(PopCount(targetReady) <= 1.U, "RT request may be projected ready for at most one target")
    RtSemanticAuditScaffold.check(!(freeSidecars(bank)(row) && targetReady.asUInt.orR),
      "RT request cannot be both free and target-ready")
  }

  private def validateWrite(write: Valid[RtRequestControlStoreWrite]): Unit = {
    val writeIndex = write.bits.requestControlIndex
    val stack = RtStackControl.unpack(write.bits.control.stackControl)

    when(write.valid) {
      RtSemanticAuditScaffold.check(writeIndex < params.entryCount.U, "RT request-control write index is out of range")
      when(!write.bits.executeOnly) {
        RtSemanticAuditScaffold.check(RtRequestPhase.isLegal(write.bits.control.phase), "RT request phase is reserved")
        RtSemanticAuditScaffold.check(stack.reservedZero === 0.U, "RT stack-control reserved bits must remain zero")
        RtSemanticAuditScaffold.check(stack.stackCount <= 6.U, "RT stack count exceeds the six-slot frontier")
        when(stack.stackCount =/= 0.U) {
          RtSemanticAuditScaffold.check(stack.stackTopPtr < 6.U, "RT stack top points outside the six-slot frontier")
        }
        when(stack.currentEntryValid) {
          RtSemanticAuditScaffold.check(stack.currentEntrySlot < 6.U, "RT current entry points outside the six-slot frontier")
        }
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
      val nextPhase = Mux(write.bits.executeOnly,
        RtRequestPhase.Executing, write.bits.control.phase)
      when(write.bits.executeOnly) {
        RtSemanticAuditScaffold.check(controlBanks(selectedBank)(writeRow).phase === RtRequestPhase.Queued,
          "RT execute-only update must consume a QUEUED owner")
        RtSemanticAuditScaffold.check(!write.bits.commitStateWriteEnable,
          "RT execute-only update cannot overwrite commit state")
        controlBanks(selectedBank)(writeRow).phase := RtRequestPhase.Executing
      }.otherwise {
        controlBanks(selectedBank)(writeRow) := write.bits.control
      }
      freeSidecars(selectedBank) := freeSidecars(selectedBank).bitSet(
        writeRow,
        nextPhase === RtRequestPhase.Free
      )
      for (target <- 0 until 4) {
        readySidecars(target)(selectedBank) := readySidecars(target)(selectedBank).bitSet(
          writeRow,
          nextPhase === RtRequestPhase.Ready &&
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
      RtSemanticAuditScaffold.check(bankIndex(io.bankWrite(bank).bits.requestControlIndex) === bank.U,
        "RT bank write was presented to the wrong physical bank")
    }
    val legacySelectsBank = io.write.valid &&
      bankIndex(io.write.bits.requestControlIndex) === bank.U
    RtSemanticAuditScaffold.check(!(legacySelectsBank && io.bankWrite(bank).valid),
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

/** Two-level request selector for a bank-interleaved control store.
  *
  * Each bank first chooses one row relative to its own round-robin pointer.
  * A second round-robin then chooses among non-empty banks.  Only the bank and
  * row that actually transfer advance; a blocked output holds the fully
  * reconstructed request index stable even if other ready bits change.
  */
private[rtcore] object RtRoundRobinPick {
  /** Two parallel priority encoders avoid a variable rotate followed by an
    * index adder/wrap chain. The selected index is already in absolute space.
    */
  def apply(mask: UInt, start: UInt, count: Int): UInt = {
    if (count == 1) 0.U(1.W)
    else {
      val suffix = VecInit((0 until count).map(i => mask(i) && i.U >= start)).asUInt
      Mux(suffix.orR, PriorityEncoder(suffix), PriorityEncoder(mask))
    }
  }
}

class RtBankedRoundRobinSelector(
  entryCount: Int,
  bankCount: Int,
  requestIndexBits: Int
) extends Module {
  require(entryCount > 0)
  require(bankCount > 1)
  require((bankCount & (bankCount - 1)) == 0)
  require(entryCount % bankCount == 0)
  require((BigInt(1) << requestIndexBits) >= entryCount)

  private val entriesPerBank = entryCount / bankCount
  private val bankIndexBits = log2Ceil(bankCount)
  private val rowIndexBits = math.max(1, log2Ceil(entriesPerBank))

  val io = IO(new Bundle {
    val bankReadyMask = Input(Vec(bankCount, UInt(entriesPerBank.W)))
    val issue = Decoupled(UInt(requestIndexBits.W))
  })

  private val nextBank = RegInit(0.U(bankIndexBits.W))
  private val nextRow = RegInit(VecInit(Seq.fill(bankCount)(0.U(rowIndexBits.W))))
  private val holding = RegInit(false.B)
  private val heldIndex = Reg(UInt(requestIndexBits.W))

  private val bankHasReady = VecInit(io.bankReadyMask.map(_.orR))
  private val selectedBank = Wire(UInt(bankIndexBits.W))
  selectedBank := RtRoundRobinPick(bankHasReady.asUInt, nextBank, bankCount)

  private val selectedRows = Wire(Vec(bankCount, UInt(rowIndexBits.W)))
  for (bank <- 0 until bankCount) {
    if (entriesPerBank == 1) {
      selectedRows(bank) := 0.U
    } else {
      selectedRows(bank) := RtRoundRobinPick(
        io.bankReadyMask(bank), nextRow(bank), entriesPerBank)
    }
  }

  private val selectedRow = Mux1H((0 until bankCount).map { bank =>
    (selectedBank === bank.U) -> selectedRows(bank)
  })
  private val selectedIndex = Wire(UInt(requestIndexBits.W))
  if (entriesPerBank == 1) {
    selectedIndex := selectedBank
  } else {
    selectedIndex := Cat(selectedRow, selectedBank)
  }

  io.issue.valid := holding || bankHasReady.asUInt.orR
  io.issue.bits := Mux(holding, heldIndex, selectedIndex)

  private val firedBank = io.issue.bits(bankIndexBits - 1, 0)
  private val firedRow = Wire(UInt(rowIndexBits.W))
  if (entriesPerBank == 1) {
    firedRow := 0.U
  } else {
    firedRow := (io.issue.bits >> bankIndexBits)(rowIndexBits - 1, 0)
  }

  when(io.issue.fire) {
    holding := false.B
    nextBank := Mux(firedBank === (bankCount - 1).U, 0.U, firedBank + 1.U)
    for (bank <- 0 until bankCount) {
      when(firedBank === bank.U) {
        nextRow(bank) := Mux(firedRow === (entriesPerBank - 1).U,
          0.U, firedRow + 1.U)
      }
    }
  }.elsewhen(io.issue.valid && !io.issue.ready && !holding) {
    holding := true.B
    heldIndex := selectedIndex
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
    selectedFromMask := RtRoundRobinPick(io.readyMask, nextStart, entryCount)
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
