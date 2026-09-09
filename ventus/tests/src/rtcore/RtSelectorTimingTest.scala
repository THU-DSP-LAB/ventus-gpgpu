package play.rtcore

import chisel3._
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

/** Golden cyclic-order model, independent of the hardware encoder structure. */
class RtSelectorTimingTest extends AnyFreeSpec with ChiselScalatestTester {
  private def pick(mask: BigInt, start: Int, count: Int): Option[Int] =
    (0 until count).map(i => (start + i) % count).find(mask.testBit)

  for (count <- Seq(1, 3, 8, 68, 256)) {
    s"masked selector preserves cyclic order and held ownership for $count entries" in {
      test(new RtRoundRobinSelector(count, math.max(1, chisel3.util.log2Ceil(count)))) { dut =>
        val random = new scala.util.Random(1909 + count)
        var start = 0
        var held: Option[Int] = None
        for (cycle <- 0 until 600) {
          val mask = if (cycle % 19 == 0) BigInt(0) else BigInt(count, random)
          val ready = random.nextBoolean()
          val expected = held.orElse(pick(mask, start, count))
          dut.io.readyMask.poke(mask.U)
          dut.io.issue.ready.poke(ready.B)
          dut.io.issue.valid.expect(expected.nonEmpty.B)
          expected.foreach(i => dut.io.issue.bits.expect(i.U))
          if (expected.nonEmpty && ready) {
            start = (expected.get + 1) % count
            held = None
          } else held = expected
          dut.clock.step()
        }
      }
    }
  }

  for (rows <- Seq(1, 3, 64)) {
    s"four-bank selector preserves both pointers and held ownership with $rows rows" in {
      test(new RtBankedRoundRobinSelector(4 * rows, 4,
        math.max(1, chisel3.util.log2Ceil(4 * rows)))) { dut =>
        val random = new scala.util.Random(409 + rows)
        var nextBank = 0
        val nextRow = Array.fill(4)(0)
        var held: Option[Int] = None
        for (cycle <- 0 until 800) {
          val masks = Seq.fill(4)(if (cycle % 23 == 0) BigInt(0) else BigInt(rows, random))
          val bankMask = masks.zipWithIndex.foldLeft(BigInt(0)) { case (m, (r, b)) =>
            if (r != 0) m.setBit(b) else m
          }
          val candidate = pick(bankMask, nextBank, 4).map { bank =>
            pick(masks(bank), nextRow(bank), rows).get * 4 + bank
          }
          val expected = held.orElse(candidate)
          val ready = random.nextBoolean()
          masks.zipWithIndex.foreach { case (m, b) => dut.io.bankReadyMask(b).poke(m.U) }
          dut.io.issue.ready.poke(ready.B)
          dut.io.issue.valid.expect(expected.nonEmpty.B)
          expected.foreach(i => dut.io.issue.bits.expect(i.U))
          if (expected.nonEmpty && ready) {
            val bank = expected.get % 4
            nextBank = (bank + 1) % 4
            nextRow(bank) = (expected.get / 4 + 1) % rows
            held = None
          } else held = expected
          dut.clock.step()
        }
      }
    }
  }
}
