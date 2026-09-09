# Independent RT production block. Inputs are launched by upstream registers;
# outputs are captured by downstream registers. Handshake/sideband ports remain
# timed: registered payload boundaries do NOT imply automatic timing closure.
proc rt_dc_env {name fallback} {
  if {[info exists ::env($name)] && $::env($name) ne ""} { return $::env($name) }
  return $fallback
}
proc rt_dc_main {} {
  set package_dir [file dirname [file normalize [info script]]]
  set top_name [rt_dc_env RT_DC_TOP RtSubsystem]
  if {$top_name ni {RtSubsystem RtFp32Reciprocal}} { error "unsupported RT_DC_TOP: $top_name" }
  set mode [rt_dc_env RT_DC_MODE synth]
  if {$mode ni {synth frontend}} { error "RT_DC_MODE must be synth or frontend" }
  set rtl_file [file normalize [rt_dc_env RT_DC_RTL [file join $package_dir RtSubsystem.sv]]]
  if {![file isfile $rtl_file]} { error "missing RTL: $rtl_file" }
  set tt_library [rt_dc_env RT_DC_LIBRARY ""]
  if {$mode eq "synth"} {
    if {$tt_library eq ""} { error "set RT_DC_LIBRARY to an explicit 12nm TT .db; no 22nm fallback" }
    set tt_library [file normalize $tt_library]
    if {![file isfile $tt_library]} { error "missing 12nm TT library: $tt_library" }
    if {![regexp -nocase {(n12|tcbn12|12ffc|12ffcll)} $tt_library] ||
        ![regexp -nocase {tt[^/]*\.db$} $tt_library] ||
        [regexp -nocase {(n22|tcbn22)} $tt_library]} {
      error "RT_DC_LIBRARY must identify a 12nm TT .db, not the historical 22nm library"
    }
    set lc_root [rt_dc_env SYNOPSYS_LC_ROOT ""]
    if {$lc_root eq "" || ![file executable [file join $lc_root bin lc_shell]]} {
      error "set SYNOPSYS_LC_ROOT to the installed Library Compiler root for report_lib"
    }
  }
  set period [rt_dc_env RT_DC_PERIOD_NS 0.833333333]
  set input_delay [rt_dc_env RT_DC_INPUT_DELAY_NS 0.0]
  set output_delay [rt_dc_env RT_DC_OUTPUT_DELAY_NS 0.0]
  set clock_uncertainty [rt_dc_env RT_DC_CLOCK_UNCERTAINTY_NS 0.0]
  foreach value [list $period $input_delay $output_delay $clock_uncertainty] {
    if {![string is double -strict $value] || $value < 0} { error "invalid timing budget: $value" }
  }
  if {$period <= 0 || $input_delay >= $period || $output_delay >= $period} {
    error "I/O delay must be smaller than the positive clock period"
  }
  set run_dir [file normalize [rt_dc_env RT_DC_RUN_DIR [file join $package_dir dc-$mode]]]
  if {[file exists $run_dir]} { error "refusing existing run directory; choose fresh RT_DC_RUN_DIR: $run_dir" }
  file mkdir $run_dir
  set report_dir [file join $run_dir reports]
  set result_dir [file join $run_dir results]
  set work_dir [file join $run_dir work]
  file mkdir $report_dir $result_dir $work_dir
  set manifest [open [file join $run_dir run-config.txt] w]
  puts $manifest "top=$top_name\nmode=$mode\nrtl=$rtl_file\nlibrary=$tt_library"
  puts $manifest "period_ns=$period\ninput_delay_ns=$input_delay\noutput_delay_ns=$output_delay\nclock_uncertainty_ns=$clock_uncertainty"
  if {$top_name eq "RtSubsystem"} {
    puts $manifest "boundary=production adapter held register through Memory Unit request holding; no extra FIFO"
  } else {
    puts $manifest "boundary=standalone FP32 reciprocal; input/output ready-valid remain timed"
  }
  close $manifest

  set max_cores [rt_dc_env RT_DC_MAX_CORES 4]
  if {![string is integer -strict $max_cores] || $max_cores < 1 || $max_cores > 4} {
    error "RT_DC_MAX_CORES must be between 1 and 4"
  }
  set_host_options -max_cores $max_cores
  # Frontend mode proves DC parsing/elaboration/link only; generic GTECH is not
  # a silicon process library and supplies no mapped area or timing evidence.
  if {$mode eq "frontend"} {
    set_app_var target_library ""
    set_app_var link_library "* gtech.db standard.sldb"
  } else {
    set_app_var search_path [concat [get_app_var search_path] [list $package_dir [file dirname $tt_library]]]
    set_app_var target_library [list $tt_library]
    set_app_var link_library [concat [list *] [list $tt_library] [list standard.sldb]]
  }
  define_design_lib WORK -path $work_dir
  if {![analyze -format sverilog -define {SYNTHESIS} $rtl_file]} { error "RTL analyze failed" }
  if {![elaborate $top_name -library WORK]} { error "RTL elaborate failed" }
  current_design $top_name
  if {![link]} { error "design link failed" }
  uniquify
  redirect -file [file join $report_dir check_design.rpt] { check_design }
  redirect -file [file join $report_dir hierarchy.rpt] { report_hierarchy }
  if {$mode eq "frontend"} {
    write_file -format ddc -hierarchy -output [file join $result_dir ${top_name}.unmapped.ddc]
    puts "RT_DC_FRONTEND_PASS (unmapped; no process area/timing claim)"
    return
  }

  create_clock -name rt_clk -period $period [get_ports clock]
  set_dont_touch_network [get_clocks rt_clk]
  set_clock_uncertainty $clock_uncertainty [get_clocks rt_clk]
  set_false_path -from [get_ports reset]
  set data_inputs [remove_from_collection [all_inputs] [get_ports {clock reset}]]
  set_input_delay $input_delay -clock rt_clk $data_inputs
  set_output_delay $output_delay -clock rt_clk [all_outputs]
  # No false paths through valid/ready, eligibility, FENCE or placement inputs.
  # Use stable port collections, not generic sequential pins that disappear
  # during mapping (e.g. SEQGEN enable pins). The more specific I/O group wins;
  # remaining input paths end at registers and remaining output paths launch
  # from registers. Register-to-register paths retain the rt_clk group.
  group_path -name input_to_register -from $data_inputs
  group_path -name register_to_output -to [all_outputs]
  group_path -name input_to_output -from $data_inputs -to [all_outputs] -priority 10
  redirect -file [file join $report_dir libraries.rpt] {
    list_libs
    # Only report the chosen timing library; standard.sldb is synthetic and
    # report_lib emits an error for it even when the command returns success.
    set target_lib [get_libs [file rootname [file tail $tt_library]]]
    if {[sizeof_collection $target_lib] != 1} { error "target .db/library name mismatch" }
    if {![report_lib [get_object_name $target_lib]]} {
      error "report_lib failed; check SYNOPSYS_LC_ROOT and Library Compiler licensing"
    }
  }
  redirect -file [file join $report_dir check_timing_precompile.rpt] { check_timing -verbose }
  # Preserve the constrained frontend state before the long mapping command.
  # This is NOT a checkpoint of compile_ultra's internal optimization phases.
  write_file -format ddc -hierarchy -output [file join $result_dir ${top_name}.precompile.ddc]
  write_sdc [file join $result_dir ${top_name}.precompile.sdc]
  compile_ultra -no_autoungroup
  # Save the completed mapping before report generation can fail.
  write_file -format ddc -hierarchy -output [file join $result_dir ${top_name}.ddc]
  write_file -format verilog -hierarchy -output [file join $result_dir ${top_name}.mapped.v]
  write_sdc [file join $result_dir ${top_name}.sdc]
  redirect -file [file join $report_dir qor.rpt] { report_qor }
  redirect -file [file join $report_dir area_hier.rpt] { report_area -hierarchy }
  redirect -file [file join $report_dir resources_hier.rpt] { report_resources -hierarchy }
  redirect -file [file join $report_dir timing_max_100.rpt] {
    report_timing -delay_type max -max_paths 100 -nworst 10 -input_pins -nets \
      -transition_time -capacitance -significant_digits 4
  }
  redirect -file [file join $report_dir constraint_all_violators.rpt] {
    report_constraint -all_violators -significant_digits 4
  }
  redirect -file [file join $report_dir check_design_postcompile.rpt] { check_design }
  redirect -file [file join $report_dir check_timing_postcompile.rpt] { check_timing -verbose }
  puts "RT_DC_SYNTH_COMPLETE (inspect timing/constraint reports; completion is not timing closure)"
}
if {[catch {rt_dc_main} rt_dc_error]} {
  puts stderr "RT_DC_ERROR: $rt_dc_error"
  exit 2
}
exit 0
