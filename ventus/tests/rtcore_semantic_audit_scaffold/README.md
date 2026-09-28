# RTCore semantic-audit scaffold gate

`run.sh` elaborates and executes the same production `RtProductionCore`
workload twice.  The ordinary elaboration must contain no RTCore assertions,
audit counters or semantic Trace markers.  The boundary elaboration must
contain assertions and emit one closed sparse lifetime with a strict mask
shrink plus its certificate.
The test also requires the existing functional result marker to be byte-for-byte
identical between the two executions.

The elaboration switch is `VENTUS_RTCORE_SEMANTIC_AUDIT` with values `off`
(default), `certificate`, `boundary` and `diagnostic`.  This switch is read by
Scala while constructing the circuit; it is not a runtime hardware control.

Run from any directory:

```sh
ventus/tests/rtcore_semantic_audit_scaffold/run.sh
```

Set `RTCORE_AUDIT_OUTPUT_DIR` to retain logs and emitted SystemVerilog in a
specific evidence directory.
