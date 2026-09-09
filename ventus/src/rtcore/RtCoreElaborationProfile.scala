/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

/** Elaboration-only RTcore sizing.  This deliberately does not own any SM,
  * cache, LSU, bank-topology, or target-topology parameter.  Producer-unit
  * multiplicity is kept in RtCoreParams so large direct-RTL workloads can add
  * compute throughput without changing those architectural contracts.
  */
case class RtCoreElaborationProfile(
  name: String,
  core: RtCoreParams,
  schedulers: RtTargetSchedulerSetParams
)

object RtCoreElaborationProfile {
  val EnvironmentVariable = "VENTUS_RTCORE_PROFILE"
  val ProductionName = "production"
  val Sim1x1Name = "sim-1x1"

  def production(
    warpCount: Int,
    laneCount: Int,
    destinationVregBits: Int
  ): RtCoreElaborationProfile = {
    val core = RtCoreParams(
      requestEntryCount = warpCount * laneCount,
      warpCount = warpCount,
      laneCount = laneCount,
      destinationVregBits = destinationVregBits,
      nodeUnitCount = 2,
      primitiveUnitCount = 2,
      instanceUnitCount = 1)
    RtCoreElaborationProfile(ProductionName, core, RtTargetSchedulerSetParams(core))
  }

  /** Small direct-RTL workload profile.
    *
    * One complete wavefront can still be admitted atomically.  Additional
    * warps use the existing backpressure path.  Four physical request-control
    * banks, all four scheduler targets, all three compute producers, and the
    * shared complex Stack remain present; only storage/queue depths shrink.
    */
  def sim1x1(
    warpCount: Int,
    laneCount: Int,
    destinationVregBits: Int
  ): RtCoreElaborationProfile = {
    val core = RtCoreParams(
      requestEntryCount = laneCount,
      warpCount = warpCount,
      laneCount = laneCount,
      destinationVregBits = destinationVregBits,
      bankCount = 4,
      commitEntryCount = 4,
      boundaryEntryCount = 4,
      forwardSlotCount = 8,
      stackQueueDepth = 2,
      publicationQueueDepth = 2,
      nodeUnitCount = 1,
      primitiveUnitCount = 1,
      instanceUnitCount = 1)
    val schedulers = RtTargetSchedulerSetParams(
      core = core,
      nodeSlots = 4,
      primitiveSlots = 2,
      instanceSlots = 2,
      frontierSlots = 2)
    require(core.requestEntryCount >= laneCount,
      "the direct-RTL profile must admit one complete wavefront")
    require(core.bankCount == 4,
      "the direct-RTL profile must preserve the four-bank architecture")
    RtCoreElaborationProfile(Sim1x1Name, core, schedulers)
  }

  def select(
    profileName: String,
    warpCount: Int,
    laneCount: Int,
    destinationVregBits: Int
  ): RtCoreElaborationProfile = profileName match {
    case "" | ProductionName => production(warpCount, laneCount, destinationVregBits)
    case Sim1x1Name => sim1x1(warpCount, laneCount, destinationVregBits)
    case other => throw new IllegalArgumentException(
      s"unsupported $EnvironmentVariable='$other'; expected '$ProductionName' or '$Sim1x1Name'")
  }

  def fromEnvironment(
    warpCount: Int,
    laneCount: Int,
    destinationVregBits: Int
  ): RtCoreElaborationProfile = select(
    sys.env.getOrElse(EnvironmentVariable, ProductionName),
    warpCount,
    laneCount,
    destinationVregBits)
}
