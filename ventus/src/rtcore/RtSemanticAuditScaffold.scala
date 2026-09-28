/*
 * Copyright (c) 2026 International Innovation Center of Tsinghua University, Shanghai
 * Ventus is licensed under Mulan PSL v2.
 */
package rtcore

import chisel3.{Bool, Printable}

/** Elaboration-only semantic verification scaffold.
  *
  * The default is off: checks, counters and trace statements guarded by this
  * object are not elaborated.  Audit modes are passive and must never drive a
  * functional ready/valid, allocation, arbitration or state transition.
  */
object RtSemanticAuditScaffold {
  val EnvironmentVariable = "VENTUS_RTCORE_SEMANTIC_AUDIT"
  val Off = "off"
  val Certificate = "certificate"
  val Boundary = "boundary"
  val Diagnostic = "diagnostic"

  val mode: String = sys.env.getOrElse(EnvironmentVariable, Off) match {
    case Certificate => Certificate
    case Boundary => Boundary
    case Diagnostic => Diagnostic
    case _ => Off
  }
  val enabled: Boolean = mode != Off
  val emitBoundaryTrace: Boolean = mode == Boundary || mode == Diagnostic

  def check(condition: => Bool): Unit = {
    if (enabled) chisel3.assert(condition)
  }

  def check(condition: => Bool, message: => String): Unit = {
    if (enabled) chisel3.assert(condition, message)
  }

  def checkPrintable(condition: => Bool, message: => Printable): Unit = {
    if (enabled) chisel3.assert(condition, message)
  }
}
