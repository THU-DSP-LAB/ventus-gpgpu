/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package play.rtcore

import chisel3._
import chisel3.util.DecoupledIO
import chiseltest._
import org.scalatest.freespec.AnyFreeSpec
import rtcore._

class RtComputeClusterTest extends AnyFreeSpec with ChiselScalatestTester {
  private val params = RtCoreParams(requestEntryCount = 8, warpCount = 2,
    laneCount = 8, issueLanesPerBeat = 4, bankCount = 4,
    boundaryEntryCount = 2, forwardSlotCount = 2)

  private def initializeOperand(in: DecoupledIO[_ <: RtComputeOperand], target: UInt): Unit = {
    in.valid.poke(false.B)
    in.bits.requestControlIndex.poke(0.U)
    in.bits.stackControl.poke(0.U)
    in.bits.frontierSlotClass.foreach(_.poke(RtTarget.Node))
    in.bits.privateData.poke(0.U)
    in.bits.globalData.poke(0.U)
    in.bits match {
      case instance: RtInstanceOperand => instance.auxiliaryData.poke(0.U)
      case _ =>
    }
    in.bits.selectedFrontierEntry.poke(0.U)
    in.bits.diagnosticOverride.poke(true.B)
    in.bits.resultKindCandidate.poke(0.U)
    in.bits.rawPayload.poke(0.U)
    in.bits.accessFault.poke(false.B)
    in.bits.faultClass.poke(0.U)
  }

  private def send(in: DecoupledIO[_ <: RtComputeOperand], owner: Int,
                   kind: Int): Unit = {
    in.bits.requestControlIndex.poke(owner.U)
    in.bits.resultKindCandidate.poke(kind.U)
    in.valid.poke(true.B)
    in.ready.expect(true.B)
  }

  for ((name, target, firstKind, secondKind) <- Seq(
    ("node Simple to Complex", 0, RtNodeResultKind.SingleChildValue, RtNodeResultKind.MultiChildValue),
    ("node Complex to Simple", 0, RtNodeResultKind.MultiChildValue, RtNodeResultKind.SingleChildValue),
    ("primitive boundary to miss", 1, RtPrimitiveResultKind.AnyHitBoundaryValue, RtPrimitiveResultKind.NoCandidateValue),
    ("instance Simple to Complex", 2, RtInstanceResultKind.NoBlasWorkValue, RtInstanceResultKind.EnterBlasValue))) {
    s"$name keeps its prepared owner and route when another unit finishes under backpressure" in {
      val parallel = params.copy(nodeUnitCount = 2, primitiveUnitCount = 2, instanceUnitCount = 2)
      test(new RtComputeCluster(parallel, 1, 1, 1)).withAnnotations(Seq(IcarusBackendAnnotation)) { dut =>
        initializeOperand(dut.io.nodeOperand, RtTarget.Node)
        initializeOperand(dut.io.primitiveOperand, RtTarget.Primitive)
        initializeOperand(dut.io.instanceOperand, RtTarget.Instance)
        dut.io.nodeResult.ready.poke(false.B)
        dut.io.primitiveResult.ready.poke(false.B)
        dut.io.instanceResult.ready.poke(false.B)
        val inputs: Seq[DecoupledIO[_ <: RtComputeOperand]] =
          Seq(dut.io.nodeOperand, dut.io.primitiveOperand, dut.io.instanceOperand)
        val in = inputs(target)
        val valid = Seq(dut.io.nodeResult.valid, dut.io.primitiveResult.valid, dut.io.instanceResult.valid)(target)
        val ready = Seq(dut.io.nodeResult.ready, dut.io.primitiveResult.ready, dut.io.instanceResult.ready)(target)
        val header = Seq(dut.io.nodeResult.bits.header, dut.io.primitiveResult.bits.header,
          dut.io.instanceResult.bits.header)(target)
        def awaitResult(): Unit = {
          var cycles = 0
          while (!valid.peekBoolean() && cycles < 8) { dut.clock.step(); cycles += 1 }
          valid.expect(true.B)
        }
        // A legal transfer from unit 0 establishes RR history deterministically.
        ready.poke(true.B)
        send(in, 0, firstKind)
        dut.clock.step()
        in.valid.poke(false.B)
        awaitResult()
        dut.clock.step()
        ready.poke(false.B)

        send(in, 1, firstKind)
        dut.clock.step()
        send(in, 2, secondKind)
        dut.clock.step()
        in.valid.poke(false.B)
        // Unit 0 is now visible to Commit C0; unit 1 completes one cycle later.
        // Neither payload nor Simple/Complex classification may change while
        // that result waits through C1/C2 or downstream backpressure.
        awaitResult()
        for (_ <- 0 until 6) {
          valid.expect(true.B)
          header.requestControlIndex.expect(1.U)
          header.resultKind.expect(firstKind.U)
          dut.clock.step()
        }
        ready.poke(true.B)
        dut.clock.step()
        valid.expect(true.B)
        header.requestControlIndex.expect(2.U)
        header.resultKind.expect(secondKind.U)
        dut.clock.step()
        valid.expect(false.B)

        // Reset clears a held grant as well as the physical-unit result.
        ready.poke(false.B)
        send(in, 3, firstKind)
        dut.clock.step()
        in.valid.poke(false.B)
        awaitResult()
        dut.clock.step()
        dut.reset.poke(true.B)
        dut.clock.step()
        dut.reset.poke(false.B)
        valid.expect(false.B)
      }
    }
  }

  "producer-local output holdings progress independently without a max-width arbiter" in {
    test(new RtComputeCluster(params, 1, 1, 1)) { dut =>
      initializeOperand(dut.io.nodeOperand, RtTarget.Node)
      initializeOperand(dut.io.primitiveOperand, RtTarget.Primitive)
      initializeOperand(dut.io.instanceOperand, RtTarget.Instance)
      dut.io.nodeResult.ready.poke(false.B)
      dut.io.primitiveResult.ready.poke(false.B)
      dut.io.instanceResult.ready.poke(false.B)

      send(dut.io.nodeOperand, 1, RtNodeResultKind.MultiChildValue)
      send(dut.io.primitiveOperand, 2, RtPrimitiveResultKind.AnyHitBoundaryValue)
      send(dut.io.instanceOperand, 3, RtInstanceResultKind.NoBlasWorkValue)
      dut.clock.step()
      dut.io.nodeOperand.valid.poke(false.B)
      dut.io.primitiveOperand.valid.poke(false.B)
      dut.io.instanceOperand.valid.poke(false.B)
      dut.clock.step()

      dut.io.nodeResult.valid.expect(true.B)
      dut.io.primitiveResult.valid.expect(true.B)
      dut.io.instanceResult.valid.expect(true.B)
      dut.io.nodeResult.bits.header.requestControlIndex.expect(1.U)
      dut.io.primitiveResult.bits.header.requestControlIndex.expect(2.U)
      dut.io.instanceResult.bits.header.requestControlIndex.expect(3.U)

      dut.io.primitiveResult.ready.poke(true.B)
      dut.clock.step()
      dut.io.nodeResult.valid.expect(true.B)
      dut.io.instanceResult.valid.expect(true.B)
    }
  }

  "parallel node units accept independent owners and preserve both results" in {
    val parallelParams = params.copy(nodeUnitCount = 2)
    test(new RtComputeCluster(parallelParams, 1, 1, 1)) { dut =>
      initializeOperand(dut.io.nodeOperand, RtTarget.Node)
      initializeOperand(dut.io.primitiveOperand, RtTarget.Primitive)
      initializeOperand(dut.io.instanceOperand, RtTarget.Instance)
      dut.io.nodeResult.ready.poke(false.B)
      dut.io.primitiveResult.ready.poke(false.B)
      dut.io.instanceResult.ready.poke(false.B)

      send(dut.io.nodeOperand, 1, RtNodeResultKind.SingleChildValue)
      dut.clock.step()
      send(dut.io.nodeOperand, 2, RtNodeResultKind.MultiChildValue)
      dut.clock.step()
      dut.io.nodeOperand.valid.poke(false.B)
      dut.clock.step(2)

      dut.io.nodeOperand.ready.expect(false.B)
      dut.io.nodeResult.ready.poke(true.B)
      var observed = Set.empty[BigInt]
      for (_ <- 0 until 4) {
        if (dut.io.nodeResult.valid.peekBoolean()) {
          observed += dut.io.nodeResult.bits.header.requestControlIndex.peek().litValue
        }
        dut.clock.step()
      }
      assert(observed == Set(BigInt(1), BigInt(2)))
    }
  }
}
