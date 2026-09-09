# Independent RT subsystem synthesis

The top is **RtSubsystem**, the same module instantiated by production `pipe`:

```text
SM issue / operand registers
  -> RtShaderCoreAdapter [existing held warp + operand packet]
  -> RtProductionCore [Frontend, Control, scheduler, units, Commit]
  -> RtMemoryUnit [one request holding + unified outstanding/response state]
  -> memoryRequest / memoryResponse
  -> external RtCurrentVentusMemoryBackend -> existing Shared / L1D
```

SM scoreboard/issue reservation, placement registers and FENCE producer stay
outside. Their actual eligibility/placement/FENCE/packet-complete ports are
present and timed, not tied to constants. Return paths include vector writeback,
release, frontend fault and memory protocol fault. Resident debug snapshots and
unused telemetry are not promoted to new top-level pins just to keep them alive
in synthesis. The current adapter input remains the native `vExeData`; DC may
prune fields unused by RT, such as the third vector operand.

No additional boundary FIFO/register is inserted. Existing adapter held state,
frontend completion state, Memory Unit request holding and response holding
remain the data boundaries. `ready`, input validation and some sidebands can be
combinational: a registered payload is **not** proof of timing closure. The DC
script times these paths, with only reset excluded. Zero default I/O delays and
clock uncertainty represent ideal external launch/capture registers for block
exploration, not full-chip signoff. Override them to reserve real external
clock-to-Q/setup, interconnect and uncertainty budgets. No output load is
assumed by default; add the actual integration load/drive constraints before
signoff or comparing physical PPA.

## Generate locally

From gpgpu, with Java/Mill and installed firtool 1.62.0:

```bash
CHISEL_FIRTOOL_PATH=/opt/circt/firtool/1.62.0/bin \
  bash synth/rtcore/prepare.sh out/rt-subsystem-package production
```

The output directory must not exist. The package contains self-contained
`RtSubsystem.sv`, the DC script, build log/profile, source hashes and
`SHA256SUMS`. No source-dependent elaboration or full SM RTL is needed on the
EDA server. A new source iteration regenerates a new package directory.
`sim-1x1` is an optional reduced RT capacity/unit profile, not the default PPA
point; it still preserves four Control banks and all target types. Production
is 256 requests, four banks, Node/Primitive/Instance = 2/2/1, 32 unified memory
IDs and the unchanged eight-warp/32-lane SM interface.

## Run DC on the EDA server

Copy the generated package to a fresh task directory, without any PDK files.
Verify `sha256sum -c SHA256SUMS` there. The script has **no 22nm fallback**.

```bash
export RT_DC_LIBRARY=/path/to/12nm/tcbn12...tt...db
export SYNOPSYS_LC_ROOT=/path/to/installed/lc/X-2025.06
export RT_DC_RUN_DIR=/path/to/new-rt-dc-run
dc_shell -f run_dc.tcl > dc.log 2>&1
```

The explicitly selected library must be a 12nm TT `.db`. Defaults: 1.2 GHz
(`RT_DC_PERIOD_NS=0.833333333`), four DC cores, hierarchical `compile_ultra
-no_autoungroup`. Optional budgets: `RT_DC_INPUT_DELAY_NS`,
`RT_DC_OUTPUT_DELAY_NS`, `RT_DC_CLOCK_UNCERTAINTY_NS`. Reports include actual
library information, hierarchy, area, resources, timing, all violated
constraints and `check_design`/`check_timing`. Results include DDC, mapped
Verilog and SDC. Do not claim 1.2 GHz closure unless the reports establish it.

Per the 2026-09-07 run policy, DC jobs have **no wall-clock or CPU-time limit**:
do not wrap synthesis in `timeout` or configure a scheduler runtime limit.
Use a detached background launch with persistent logs and an exit-status file
so SSH disconnection does not interrupt the run. Keep the four-core DC budget
and memory safeguards; removing the time limit does not remove these limits.
The script saves constrained `*.precompile.ddc`/SDC before mapping and saves
the mapped outputs immediately after `compile_ultra`, before final reports.
The precompile DDC preserves frontend work only; it cannot resume an internal
mapping/global-optimization phase interrupted inside `compile_ultra`.

On `dsplab_eda` (192.168.122.2), the verified installed TT library is:

```text
/vmshare/pdk/install/tsmc_n12_CLN12FFCLL/TSMCHOME/digital/Front_End/timing_power_noise/NLDM/tcbn12ffcllbwp6t16p96cpd_120a/tcbn12ffcllbwp6t16p96cpdtt0p8v25c.db
```

This selects N12 FFCLL CPD, TT / 0.8 V / 25 C, not LVT/ULVT. The `/pdk` link
alone does not enumerate this installation. Set
`SYNOPSYS_LC_ROOT=/eda/synopsys/tools_patched/lc/X-2025.06` for `report_lib`;
DC can read `.db` without that setting, but library reporting fails with
LCSH-3. The script requires the executable LC root before mapping and reports
only the selected timing library, not synthetic `standard.sldb`. The timing
library's internal name must match the `.db` basename. When using address-space limits, also set
`OPENBLAS_NUM_THREADS=1 OMP_NUM_THREADS=1 MKL_NUM_THREADS=1` to avoid unrelated
BLAS startup threads reserving excessive virtual memory. These settings do
not change the four-core DC mapping budget.

When the 12nm library is not yet available, **frontend-only** validation can
check DC parsing, elaboration and linkage with its built-in generic GTECH:

```bash
RT_DC_MODE=frontend RT_DC_RUN_DIR=/path/to/new-frontend-check \
  dc_shell -f run_dc.tcl > dc-frontend.log 2>&1
```

This does not run technology mapping and supplies no silicon area/timing
result. It does not load the historical 22nm PDK. Every DC run requires a fresh
output directory, preventing accidental replacement of prior evidence.

## Isolated reciprocal iteration

The same script can map the seven-cycle FP32 reciprocal without the rest of RT:

```bash
./mill -i 'ventus[6.4.0].runMain' rtcore.RtFp32ReciprocalGen out/rcp-rtl
# On the EDA server, with the explicit N12 TT library and LC root set as above:
RT_DC_TOP=RtFp32Reciprocal RT_DC_RTL=/path/to/RtFp32Reciprocal.sv \
  RT_DC_MAX_CORES=1 RT_DC_RUN_DIR=/path/to/new-rcp-dc \
  dc_shell -f run_dc.tcl > rcp-dc.log 2>&1
```

`RT_DC_MAX_CORES` accepts 1–4 (default 4). The normal subsystem top, constraints
and preparation flow are unchanged. Reciprocal ready/valid are still timed;
isolated block closure is not full-subsystem or physical timing closure.
