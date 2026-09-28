# RTCore semantic-audit scaffold gate

`run.sh` elaborates and executes the same production `RtProductionCore`
workload twice.  The ordinary elaboration must contain no RTCore assertions,
audit counters or semantic Trace markers.  The boundary elaboration contains
the proof monitor and emits sparse lifetime records plus a
`rtcore_foundation_closure_v1` summary only at quiescent release.  The strict
subset result must remain byte-for-byte identical between off and audit runs.

The gate then combines three bounded native workloads: strict-subset
continuation, two transformed instances with public-input reload, and 64
complete frontend lifetimes that reuse a hardware-warp binding only after
release.  A publication test separately holds one request for four cycles and
checks that its owner, sector, fragment and address remain stable.  The three
closure summaries together cover all five restore edges, seven holder classes,
early-release eligibility blocking, peak resources and quiescent reuse.  Ventus
does not add a generation field for this proof.

The elaboration switch is `VENTUS_RTCORE_SEMANTIC_AUDIT` with values `off`
(default), `certificate`, `boundary` and `diagnostic`.  This switch is read by
Scala while constructing the circuit; it is not a runtime hardware control.

Run from any directory:

```sh
ventus/tests/rtcore_semantic_audit_scaffold/run.sh
```

Set `RTCORE_AUDIT_OUTPUT_DIR` to retain logs and emitted SystemVerilog in a
specific evidence directory.
