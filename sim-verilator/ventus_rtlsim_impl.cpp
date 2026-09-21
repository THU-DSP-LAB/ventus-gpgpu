#include "ventus_rtlsim_impl.hpp"
#include "Vdut.h"
#include "Vdut_RtPrimitiveUnit.h"
#include "Vdut_SM_wrapper.h"
#include "Vdut___024root.h"
#include "ventus_rtlsim.h"
#include "verilated.h"
#include <algorithm>
#include <cerrno>
#include <csignal>
#include <cstdint>
#include <cstdlib>
#include <fstream>
#include <fmt/core.h>
#include <functional>
#include <iostream>
#include <limits>
#include <memory>
#include <optional>
#include <stdexcept>
#include <spdlog/common.h>
#include <spdlog/formatter.h>
#include <spdlog/sinks/basic_file_sink.h>
#include <spdlog/sinks/stdout_color_sinks.h>
#include <string>
#include <sys/prctl.h>
#include <sys/wait.h>
#include <utility>

#ifdef ENABLE_GVM
#include "gvm.hpp"
#endif
#include "pmu_snapshot_copy.inc"
#include "rt_pmu_sample.inc"

constexpr uint64_t HALF_CYCLE_TIME = 5;

//
// cleanup at exit
//
static std::vector<ventus_rtlsim_t*> g_instances;

static uint32_t rtl_parameter_u32(const char* name) {
    auto it = rtl_parameters.find(name);
    if (it == rtl_parameters.end() || it->second < 0) {
        throw std::runtime_error(fmt::format("RTL parameter {} is missing or invalid", name));
    }
    return static_cast<uint32_t>(it->second);
}

// cleanup: mainly for Verilator FST waveform dump
// tfp->close() is necessary to save complete waveform to file
//  or the fst file may be corrupted, or lose some data at the end
//  in this case, a .fst.hier file appears. 
static void cleanup() {
    for (auto* sim : g_instances) {
        if (sim->tfp)
            sim->tfp->close(); // save waveform to file
        // No need to delete tfp, the process is exiting
        // delete sim->tfp; // This will cause segfault sometimes, why?
        sim->tfp = nullptr;
    }
    g_instances.clear();
}

// register cleanup function after g_instances is constructed
// so that cleanup() is called before g_instances is destructed
struct CleanupRegister {
    CleanupRegister() { std::atexit(cleanup); }
} _cleanup_register;

//
// cleanup at interrupt or abort
//

static volatile std::sig_atomic_t g_interrupt = false;
static volatile std::sig_atomic_t g_aborted = false;
static std::optional<struct sigaction> g_sigabort_old = std::nullopt;
void signal_interrupt_handler(int signum) { g_interrupt = true; }
void signal_abort_handler(int signum) { g_aborted = true; }

//
// Helpers
//

// convert log level string to spdlog level enum
static spdlog::level::level_enum get_log_level(const char* level) {
    if (level == nullptr) {
        // set to default level later
    } else if (strcmp(level, "trace") == 0) {
        return spdlog::level::trace;
    } else if (strcmp(level, "debug") == 0) {
        return spdlog::level::debug;
    } else if (strcmp(level, "info") == 0) {
        return spdlog::level::info;
    } else if (strcmp(level, "warn") == 0) {
        return spdlog::level::warn;
    } else if (strcmp(level, "error") == 0) {
        return spdlog::level::err;
    } else if (strcmp(level, "critical") == 0) {
        return spdlog::level::critical;
    }
    std::cerr << "Log level unrecognized: \"" << level << "\", set to default: \"trace\"" << std::endl;
    return spdlog::level::trace;
}

// log formatter
class Formatter_ventus_rtlsim : public spdlog::formatter {
public:
    Formatter_ventus_rtlsim(std::function<std::string()> callback)
        : m_callback(callback) {};

    void format(const spdlog::details::log_msg& msg, spdlog::memory_buf_t& dst) override {
        std::string basic_info = fmt::format("[RTL {0:>8}]", spdlog::level::to_string_view(msg.level));
        std::string cb_info = m_callback ? m_callback() : "";
        std::string newline = "\n";
        dst.append(basic_info.data(), basic_info.data() + basic_info.size());
        dst.append(cb_info.data(), cb_info.data() + cb_info.size());
        dst.append(msg.payload.begin(), msg.payload.end());
        dst.append(newline.data(), newline.data() + newline.size());
    }

    std::unique_ptr<spdlog::formatter> clone() const override {
        return std::make_unique<Formatter_ventus_rtlsim>(m_callback);
    }

private:
    std::function<std::string()> m_callback;
};

//
// RTLSIM implementation
//

void ventus_rtlsim_t::constructor(const ventus_rtlsim_config_t* config_) {
    // copy and check sim config
    config = *config_;
    if (config.log.file.enable && config.log.file.filename == nullptr) {
        std::cerr << "Log file name not given, set to default: logs/ventus_rtlsim.log" << std::endl;
        config.log.file.filename = "logs/ventus_rtlsim.log";
    }
    if (config.waveform.enable && config.waveform.filename == NULL) {
        std::cerr << "waveform enabled but fst filename is NULL, set to default: logs/ventus_rtlsim.fst" << std::endl;
        config.waveform.filename = "logs/ventus_rtlsim.fst";
    }
    if (config.snapshot.enable && config.snapshot.filename == NULL) {
        std::cerr << "waveform enabled but fst filename is NULL, set to default: logs/ventus_rtlsim.snapshot.fst"
                  << std::endl;
        config.snapshot.filename = "logs/ventus_rtlsim.snapshot.fst";
    }
    config.verilator.argc = 0;
    config.verilator.argv = nullptr;

    // init logger
    try {
        std::vector<spdlog::sink_ptr> sinks;
        if (config.log.file.enable) {
            auto file_sink = std::make_shared<spdlog::sinks::basic_file_sink_mt>(config.log.file.filename);
            file_sink->set_level(get_log_level(config.log.file.level));
            sinks.push_back(file_sink);
        }
        if (config.log.console.enable) {
            auto console_sink = std::make_shared<spdlog::sinks::stdout_color_sink_mt>();
            console_sink->set_level(get_log_level(config.log.console.level));
            sinks.push_back(console_sink);
        }
        logger = std::make_shared<spdlog::logger>("VentusRTLsim_logger", sinks.begin(), sinks.end());
#ifdef ENABLE_GVM
        gvm.logger = logger;
#endif // ENABLE_GVM
        logger->set_level(get_log_level(config.log.level));
        logger->flush_on(spdlog::level::err);

        // set logger formatter
        auto func_log_prefix
            = [&contextp = std::as_const(contextp)]() -> std::string { return fmt::format("@{} ", contextp->time()); };
        auto formatter = std::make_unique<Formatter_ventus_rtlsim>(func_log_prefix);
        logger->set_formatter(std::move(formatter));

        // set logger error handler
        auto func_log_error_handler = [](const std::string& msg) {
            std::cerr << "VentusRTLsim_logger error: " << msg << std::endl;
            std::abort();
        };
        logger->set_error_handler(func_log_error_handler);
    } catch (const spdlog::spdlog_ex& ex) {
        std::cerr << "Log initialization failed: " << ex.what() << std::endl;
        exit(1);
    }

    // init Verilator simulation context
    contextp = new VerilatedContext;
    contextp->debug(0);
    contextp->randReset(0);
    contextp->traceEverOn(true);
    snapshots.is_child = false;
    snapshots.children_pid.clear();

    // load Verilator runtime arguments
    const char* verilator_runtime_args_default[] = { "+verilator+seed+10086" };
    contextp->commandArgsAdd(
        sizeof(verilator_runtime_args_default) / sizeof(verilator_runtime_args_default[0]),
        verilator_runtime_args_default
    );
    if (config_->verilator.argc > 0 && config_->verilator.argv)
        contextp->commandArgs(config_->verilator.argc, config_->verilator.argv);

    // instantiate hardware
    dut = new Vdut();
    cta = new Cta(logger);
    pmem = std::make_unique<PhysicalMemory>(config.pmem.auto_alloc, config.pmem.pagesize, logger);
    need_icache_invalidate = false;
    pmu_num_sm = rtl_parameter_u32("num_sm");
    if (pmu_num_sm != GENERATED_PMU_NUM_SM) {
        logger->critical(
            "PMU snapshot code was generated for {} SM counters, but RTL parameter num_sm={}. "
            "Regenerate this backend from the matching RTL parameters.",
            GENERATED_PMU_NUM_SM, pmu_num_sm
        );
        std::abort();
    }
    pmu_snapshot.num_sm = pmu_num_sm;
    pmu_snapshot.has_dcache = true;
    pmu_snapshot.pipeline.resize(pmu_num_sm);
    pmu_snapshot.inst_class.resize(pmu_num_sm);
    pmu_snapshot.dcache.resize(pmu_num_sm);
    rt_pmu.resize(pmu_num_sm);
    for (auto& sm : rt_pmu) {
        sm.backend_transactions.resize(GENERATED_RT_PMU_OUTSTANDING_ENTRIES);
        sm.pre_node_state.resize(GENERATED_RT_PMU_NODE_UNITS);
        sm.pre_node_children.resize(GENERATED_RT_PMU_NODE_UNITS);
        sm.node_owner_children.resize(GENERATED_RT_PMU_NODE_UNITS);
        sm.pre_primitive_state.resize(GENERATED_RT_PMU_PRIMITIVE_UNITS);
        sm.pre_primitive_kind.resize(GENERATED_RT_PMU_PRIMITIVE_UNITS);
    }
    const char* sample_path = std::getenv("VENTUS_RT_PMU_SAMPLES_JSONL");
    const char* interval_text = std::getenv("VENTUS_RT_PMU_INTERVAL_CYCLES");
    if (sample_path && *sample_path && interval_text && *interval_text) {
        errno = 0;
        char* end = nullptr;
        const unsigned long long parsed = std::strtoull(interval_text, &end, 10);
        if (errno || end == interval_text || *end || parsed == 0 ||
            parsed > std::numeric_limits<uint64_t>::max() / 2) {
            logger->error("Invalid VENTUS_RT_PMU_INTERVAL_CYCLES={}", interval_text);
        } else {
            std::ofstream out(sample_path, std::ios::trunc);
            if (!out) {
                logger->error("Cannot open RT PMU samples {}", sample_path);
            } else {
                rt_pmu_samples_path = sample_path;
                rt_pmu_sample_interval_cycles = static_cast<uint64_t>(parsed);
                rt_pmu_next_sample_cycle = rt_pmu_sample_interval_cycles;
                logger->info("RT PMU periodic samples: {} every {} cycles", rt_pmu_samples_path,
                             rt_pmu_sample_interval_cycles);
            }
        }
    } else if ((sample_path && *sample_path) || (interval_text && *interval_text)) {
        logger->warn("RT PMU periodic samples require both VENTUS_RT_PMU_SAMPLES_JSONL and "
                     "VENTUS_RT_PMU_INTERVAL_CYCLES");
    }

    // waveform traces (FST)
    if (config.waveform.enable) {
        tfp = new VerilatedFstC;
        dut->trace(tfp, config.waveform.levels);
        tfp->open(config.waveform.filename);
        // sig abort
        struct sigaction sa;
        sa.sa_handler = signal_abort_handler;
        sa.sa_flags = 0;
        sigemptyset(&sa.sa_mask);
        struct sigaction sa_old;
        sigaction(SIGABRT, &sa, &sa_old);
        g_sigabort_old = sa_old;
        // sig interrupt
        sa.sa_handler = signal_interrupt_handler;
        sigaction(SIGINT, &sa, nullptr);
    } else {
        tfp = nullptr;
    }

    // push into global instances, prepare cleanup at exit
    g_instances.push_back(this);

    // get ready to run
    snapshot_fork(); // initial snapshot at sim_time = 0
    last_pmu_progress_time = contextp->time();
    last_pmu_progress_value = 0;
    dut_reset();
}

const ventus_rtlsim_step_result_t* ventus_rtlsim_t::step() {
    step_status.error = contextp->gotFinish() || contextp->gotError();
    step_status.time_exceed = contextp->time() >= config.sim_time_max;
    step_status.idle = cta->is_idle();
    step_status.hang = false;
    if (step_status.error || step_status.time_exceed) {
        return &step_status;
    }
    bool sim_got_error = false;

    //
    // clock step
    //
    contextp->timeInc(HALF_CYCLE_TIME);
    dut->clock = !dut->clock;

    //
    // Delta time before negedge(clk)
    // apply outside stimuli to DUT
    //
    if (dut->clock == 0) {
        // Thread-block dispatch to GPU (stimuli)
        cta->apply_to_dut(dut);

        // Thread-block return from GPU (stimuli)
        dut->io_host_rsp_ready = 1;
        dut->io_perfDump = cta->is_idle();
        dut->io_perfDumpSummary = need_perf_dump_summary;

        // Assert Verilated memory IO type: must be VlWide
        static_assert(VlIsVlWide<std::decay<decltype(dut->io_mem_rd_data)>::type>::value, "Check io_mem type");
        static_assert(VlIsVlWide<std::decay<decltype(dut->io_mem_wr_data)>::type>::value, "Check io_mem type");
        static_assert(VlIsVlWide<std::decay<decltype(dut->io_mem_wr_mask)>::type>::value, "Check io_mem type");

        // Physical memory access - read
        if (dut->io_mem_rd_en) {
            uint64_t rd_addr = dut->io_mem_rd_addr;
            pmem->read(rd_addr, dut->io_mem_rd_data.data(), dut->io_mem_rd_data.Words * 4);
        }
        // Physical memory access - write
        if (dut->io_mem_wr_en) {
            uint64_t wr_addr = dut->io_mem_wr_addr;
            bool* mask = new bool[dut->io_mem_wr_mask.Words * 32];
            for (int idx = 0; idx < dut->io_mem_wr_mask.Words; idx++) {
                uint32_t mask_raw = dut->io_mem_wr_mask[idx];
                for (int bit = 0; bit < 32; bit++) {
                    mask[bit + idx * 32] = mask_raw & 0x1;
                    mask_raw >>= 1;
                }
            }
            if (!pmem->write(wr_addr, dut->io_mem_wr_data.data(), mask, dut->io_mem_wr_data.Words * 4)) {
                sim_got_error = true;
            }
            delete[] mask;
        }
    }

    //
    // Delta time before posedge(clk)
    // Check for Valid-Ready fire
    //
    if (dut->clock == 1) {
        sample_rt_pmu_preedge();
        // Thread-block dispatch to GPU (handshake OK)
        if (dut->io_host_req_valid && dut->io_host_req_ready) {
            uint32_t wg_id = dut->io_host_req_bits_host_wg_id;
            uint32_t wg_idx, kernel_id;
            std::string kernel_name;
            assert(cta->wg_get_info(kernel_name, kernel_id, wg_idx));
            cta->wg_dispatched();
            ++workgroups_dispatched;
            logger->debug(fmt::format(
                "block{0:<2} dispatched to GPU (kernel{1:<2} {2} block{3:<2})", wg_id, kernel_id, kernel_name, wg_idx
            ));
        }
        // Thread-block return from GPU (handshake OK)
        if (dut->io_host_rsp_valid && dut->io_host_rsp_ready) {
            uint32_t wg_id = dut->io_host_rsp_bits_inflight_wg_buffer_host_wf_done_wg_id;
            cta->wg_finish(wg_id);
            ++workgroups_finished;
        }
        dut->io_icache_invalidate = need_icache_invalidate;
        need_icache_invalidate = false;
    }

    //
    // Eval
    //
    dut->eval();
    if (dut->clock == 1) {
        sample_rt_pmu_postedge();
    }
    waveform_dump();
    if (dut->clock == 1 && need_perf_dump_summary) {
        need_perf_dump_summary = false;
    }

    //
    // Abort?
    //
    if (g_interrupt) {
        destructor(false);
        std::exit(130);
    }
    if (g_aborted) {
        destructor(false);
        if (g_sigabort_old.has_value()) {
            sigaction(SIGABRT, &(g_sigabort_old.value()), nullptr);
            g_sigabort_old = std::nullopt;
            raise(SIGABRT); // 让进程按默认方式终止，允许Coredump
        } else {
            std::exit(EXIT_FAILURE);
        }
    }

    //
    // Clock output
    //
    if (contextp->time() % 10000 == 0) {
        logger->debug("");
    }

#ifdef ENABLE_GVM
    if (contextp->time() % 2 == 1) {
        gvm.getDut();
        if (gvm.gvmStep() != 0) {
            sim_got_error = true;
            logger->critical("GVM reported fatal mismatch, stopping simulation");
        }
    }
#endif // ENABLE_GVM

    //
    // snapshot fork
    //
    step_status.error = sim_got_error || contextp->gotFinish() || contextp->gotError();
    step_status.time_exceed = contextp->time() >= config.sim_time_max;
    step_status.idle = cta->is_idle();
    sample_pmu_snapshot();
    update_pmu_watchdog();
    write_rt_pmu_sample();
    if (config.snapshot.enable && config.snapshot.time_interval != 0 &&
        !step_status.time_exceed && !step_status.error &&
        contextp->time() % config.snapshot.time_interval == 0) {
        snapshot_fork();
    }

    return &step_status;
}

void ventus_rtlsim_t::sample_pmu_snapshot() {
    copy_pmu_counters_from_dut();
}

void ventus_rtlsim_t::write_rt_pmu_sample(bool final) {
    if (!rt_pmu_sample_interval_cycles || !rt_pmu_has_window || rt_pmu.empty()) return;
    const uint64_t cycle = rt_pmu[0].cycles.value;
    if (cycle == rt_pmu_last_sample_cycle || (!final && cycle < rt_pmu_next_sample_cycle)) return;
    std::ofstream out(rt_pmu_samples_path, std::ios::app);
    if (!out) {
        logger->error("Cannot append RT PMU sample {}", rt_pmu_samples_path);
        rt_pmu_sample_interval_cycles = 0;
        return;
    }
    out << "{\"schema\":4,\"cycle\":" << cycle
        << ",\"sim_time\":" << contextp->time()
        << ",\"final\":" << (final ? "true" : "false")
        << ",\"workgroups_dispatched\":" << workgroups_dispatched
        << ",\"workgroups_finished\":" << workgroups_finished
        << ",\"sms\":[";
    for (size_t sm = 0; sm < rt_pmu.size(); ++sm) {
        if (sm) out << ',';
        const auto& pmu = rt_pmu[sm];
        const auto& pipe = pmu_snapshot.pipeline[sm];
        const auto& dcache = pmu_snapshot.dcache[sm];
        auto scalar = [&](const char* name, const rt_pmu_counter_t& counter) {
            out << ",\"" << name << "\":" << counter.value;
        };
        auto counters = [&](const char* name, const auto& values) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << values[i].value;
            }
            out << ']';
        };
        auto gauges = [&](const char* name, const auto& values) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << values[i];
            }
            out << ']';
        };
        auto latency_values = [&](const char* name, const auto& values, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << select(values[i]);
            }
            out << ']';
        };
        auto shadow_values = [&](const char* name, const auto& values, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << select(values[i]).value;
            }
            out << ']';
        };
        auto directory_values = [&](const char* name, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < pmu.scene_slot_directories.size(); ++i) {
                if (i) out << ',';
                out << select(pmu.scene_slot_directories[i]);
            }
            out << ']';
        };
        out << "{\"sm\":" << sm
            << ",\"shader_issued\":" << pipe.total_scalar_issued + pipe.total_vector_issued
            << ",\"l1d_requests\":" << dcache.total_req;
        counters("node_accept", pmu.node_accept);
        counters("node_result", pmu.node_result);
        counters("node_compute_cycles", pmu.node_compute_cycles);
        counters("node_output_held_cycles", pmu.node_output_held_cycles);
        counters("node_credit_wait_cycles", pmu.node_credit_wait_cycles);
        counters("primitive_accept", pmu.primitive_accept);
        counters("primitive_result", pmu.primitive_result);
        counters("primitive_compute_cycles", pmu.primitive_compute_cycles);
        counters("primitive_output_held_cycles", pmu.primitive_output_held_cycles);
        counters("primitive_credit_wait_cycles", pmu.primitive_credit_wait_cycles);
        scalar("instance_accept", pmu.instance_accept);
        scalar("instance_result", pmu.instance_result);
        scalar("instance_compute_cycles", pmu.instance_compute_cycles);
        counters("fetch_request_accept", pmu.fetch_request_accept);
        counters("fetch_request_stall_cycles", pmu.fetch_request_stall_cycles);
        counters("fetch_response_accept", pmu.fetch_response_accept);
        counters("fetch_response_stall_cycles", pmu.fetch_response_stall_cycles);
        gauges("fetch_outstanding", pmu.fetch_outstanding);
        counters("memory_request_accept", pmu.memory_request_accept);
        counters("memory_request_stall_cycles", pmu.memory_request_stall_cycles);
        counters("commit_offer_accept", pmu.commit_offer_accept);
        counters("commit_offer_stall_cycles", pmu.commit_offer_stall_cycles);
        scalar("commit_completion_accept", pmu.commit_completion_accept);
        scalar("publication_memory_request_accept", pmu.publication_memory_request_accept);
        scalar("publication_memory_response_accept", pmu.publication_memory_response_accept);
        out << ",\"publication_outstanding\":" << pmu.publication_outstanding;
        scalar("boundary_ack_accept", pmu.boundary_ack_accept);
        scalar("scene_read_requests", pmu.scene_read_requests);
        out << ",\"scene_unique_lines\":" << pmu.scene_unique_lines.size();
        scalar("scene_repeated_line_requests", pmu.scene_repeated_line_requests);
        counters("scene_reuse_distance_histogram", pmu.scene_reuse_distance_histogram);
        shadow_values("scene_shadow_hits", pmu.scene_shadow_caches,
                      [](const auto& cache) -> const auto& { return cache.rt_hits; });
        shadow_values("scene_shadow_misses", pmu.scene_shadow_caches,
                      [](const auto& cache) -> const auto& { return cache.rt_misses; });
        directory_values("scene_directory_requests",
                         [](const auto& directory) { return directory.scene_requests.value; });
        directory_values("scene_directory_requested_memory_bytes",
                         [](const auto& directory) { return directory.requested_memory_bytes.value; });
        directory_values("scene_directory_resident_active_hits",
                         [](const auto& directory) { return directory.resident_active_hits.value; });
        directory_values("scene_directory_resident_retained_hits",
                         [](const auto& directory) { return directory.resident_retained_hits.value; });
        directory_values("scene_directory_inflight_merge_hits",
                         [](const auto& directory) { return directory.inflight_merge_hits.value; });
        directory_values("scene_directory_misses",
                         [](const auto& directory) { return directory.misses.value; });
        directory_values("scene_directory_avoidable_memory_requests",
                         [](const auto& directory) { return directory.avoidable_memory_requests.value; });
        directory_values("scene_directory_local_copy_completed",
                         [](const auto& directory) { return directory.local_copy_completed.value; });
        directory_values("scene_directory_local_copy_completed_bytes",
                         [](const auto& directory) { return directory.local_copy_completed_bytes.value; });
        directory_values("scene_directory_local_copy_queue_depth",
                         [](const auto& directory) { return directory.copy_jobs.size(); });
        counters("rt_l1d_read_hits", pmu.rt_l1d_read_hits_by_role);
        counters("rt_l1d_read_misses", pmu.rt_l1d_read_misses_by_role);
        counters("rt_l1d_write_hits", pmu.rt_l1d_write_hits_by_role);
        counters("rt_l1d_write_misses", pmu.rt_l1d_write_misses_by_role);
        scalar("shared_shadow_rt_hits", pmu.shared_l1d_shadow.rt_hits);
        scalar("shared_shadow_rt_misses", pmu.shared_l1d_shadow.rt_misses);
        scalar("shared_shadow_lsu_hits", pmu.shared_l1d_shadow.lsu_hits);
        scalar("shared_shadow_lsu_misses", pmu.shared_l1d_shadow.lsu_misses);
        scalar("shared_shadow_rt_lines_evicted_by_lsu", pmu.shared_l1d_shadow.rt_lines_evicted_by_lsu);
        scalar("shared_shadow_lsu_lines_evicted_by_rt", pmu.shared_l1d_shadow.lsu_lines_evicted_by_rt);
        counters("rt_l1d_physical_requests", pmu.rt_l1d_physical_requests_by_role);
        counters("rt_l1d_classification_events", pmu.rt_l1d_classification_events_by_role);
        counters("rt_l1d_first_classification", pmu.rt_l1d_first_classification_by_role);
        counters("rt_l1d_first_classification_from_replay", pmu.rt_l1d_first_classification_from_replay_by_role);
        counters("rt_l1d_first_classification_uncached", pmu.rt_l1d_first_classification_uncached_by_role);
        counters("rt_l1d_response_without_classification", pmu.rt_l1d_response_without_classification_by_role);
        latency_values("backend_response_latency_count", pmu.backend_response_latency,
                       [](const auto& stats) { return stats.count.value; });
        latency_values("backend_response_latency_total_cycles", pmu.backend_response_latency,
                       [](const auto& stats) { return stats.total_cycles.value; });
        latency_values("backend_response_latency_max_cycles", pmu.backend_response_latency,
                       [](const auto& stats) { return stats.max_cycles; });
        scalar("memory_observer_request_mismatch", pmu.memory_observer_request_mismatch);
        scalar("memory_observer_response_mismatch", pmu.memory_observer_response_mismatch);
        scalar("l1d_classification_unmatched", pmu.l1d_classification_unmatched);
        out << '}';
    }
    out << "]}\n" << std::flush;
    if (!out) logger->error("Failed to flush RT PMU sample {}", rt_pmu_samples_path);
    rt_pmu_last_sample_cycle = cycle;
    if (cycle >= rt_pmu_next_sample_cycle) {
        rt_pmu_next_sample_cycle = cycle > std::numeric_limits<uint64_t>::max() - rt_pmu_sample_interval_cycles
            ? std::numeric_limits<uint64_t>::max()
            : cycle + rt_pmu_sample_interval_cycles;
    }
}

void ventus_rtlsim_t::write_rt_pmu_report() const {
    for (size_t sm = 0; sm < rt_pmu.size(); ++sm) {
        const auto& pmu = rt_pmu[sm];
        logger->info(
            "RT PMU SM{}: cycles={}, node accept={}, triangle accept={}, procedural accept={}, "
            "triangle waiting for all-Procedural units={} cycles",
            sm, pmu.cycles.value,
            pmu.node_accept[0].value + pmu.node_accept[1].value +
                pmu.node_accept[2].value + pmu.node_accept[3].value + pmu.node_accept[4].value,
            pmu.primitive_accept[0].value, pmu.primitive_accept[1].value,
            pmu.triangle_wait_all_procedural.value
        );
    }

    const char* path = std::getenv("VENTUS_RT_PMU_JSON");
    if (!path || !*path) return;
    std::ofstream out(path, std::ios::trunc);
    if (!out) {
        logger->error("Cannot open RT PMU report {}", path);
        return;
    }
    out << "{\"schema\":4,\"sampling\":\"pre-posedge handshake; post-posedge output transition\","
        << "\"memory_role_order\":[\"ray_state\",\"scene\",\"auxiliary\",\"resume_s3\",\"resume_s6\",\"other\"],"
        << "\"commit_offer_order\":[\"node\",\"primitive\",\"instance\",\"stack\",\"node_fault\",\"primitive_fault\",\"instance_fault\",\"frontier_fault\"],"
        << "\"histogram_upper_bounds_cycles_or_requests\":[1,2,4,8,16,32,64,128,256,512,1024,4096,16384,18446744073709551615],"
        << "\"scene_shadow_cache_configs\":[{\"bytes\":1024,\"ways\":2},{\"bytes\":2048,\"ways\":2},{\"bytes\":4096,\"ways\":2},{\"bytes\":8192,\"ways\":2},{\"bytes\":16384,\"ways\":4},{\"bytes\":32768,\"ways\":4}],"
        << "\"scene_slot_directory_policies\":[\"active_only\",\"retain_until_overwrite\"],"
        << "\"scene_slot_directory_model\":{\"roles\":[\"scene\",\"auxiliary\"],\"line_bytes\":128,\"sector_bytes\":32,\"local_copy_latency_cycles\":3,\"local_copy_ports\":1,\"trace_feedback\":false},"
        << "\"shared_l1d_shadow_config\":{\"bytes\":8192,\"ways\":2,\"line_bytes\":128},"
        << "\"time_unit_per_cycle\":" << 2 * HALF_CYCLE_TIME
        << ",\"window_valid\":" << (rt_pmu_has_window ? "true" : "false")
        << ",\"begin_time\":" << rt_pmu_begin_time
        << ",\"end_time\":" << rt_pmu_end_time << ",\"sms\":[";
    for (size_t sm = 0; sm < rt_pmu.size(); ++sm) {
        if (sm) out << ',';
        const auto& pmu = rt_pmu[sm];
        bool overflow = false;
        auto scalar = [&](const char* name, const rt_pmu_counter_t& c) {
            out << ",\"" << name << "\":" << c.value;
            overflow |= c.overflow;
        };
        auto array = [&](const char* name, const auto& values) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << values[i].value;
                overflow |= values[i].overflow;
            }
            out << ']';
        };
        auto latency_array = [&](const char* name, const auto& values, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << select(values[i]);
                overflow |= values[i].count.overflow || values[i].total_cycles.overflow;
            }
            out << ']';
        };
        auto latency_histograms = [&](const char* name, const auto& values) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << '[';
                for (size_t bucket = 0; bucket < values[i].histogram.size(); ++bucket) {
                    if (bucket) out << ',';
                    out << values[i].histogram[bucket].value;
                    overflow |= values[i].histogram[bucket].overflow;
                }
                out << ']';
            }
            out << ']';
        };
        auto shadow_array = [&](const char* name, const auto& values, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                const auto& counter = select(values[i]);
                out << counter.value;
                overflow |= counter.overflow;
            }
            out << ']';
        };
        auto directory_array = [&](const char* name, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < pmu.scene_slot_directories.size(); ++i) {
                if (i) out << ',';
                const auto& counter = select(pmu.scene_slot_directories[i]);
                out << counter.value;
                overflow |= counter.overflow;
            }
            out << ']';
        };
        auto directory_gauge = [&](const char* name, const auto& select) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < pmu.scene_slot_directories.size(); ++i) {
                if (i) out << ',';
                out << select(pmu.scene_slot_directories[i]);
            }
            out << ']';
        };
        out << "{\"sm\":" << sm;
        scalar("cycles", pmu.cycles);
        array("node_accept_by_active_children", pmu.node_accept);
        array("node_result_by_active_children", pmu.node_result);
        array("node_compute_cycles_by_active_children", pmu.node_compute_cycles);
        array("node_output_held_cycles_by_active_children", pmu.node_output_held_cycles);
        array("node_credit_wait_cycles_by_active_children", pmu.node_credit_wait_cycles);
        array("primitive_accept_triangle_procedural_other", pmu.primitive_accept);
        array("primitive_result_triangle_procedural_other", pmu.primitive_result);
        array("primitive_compute_cycles_triangle_procedural_other", pmu.primitive_compute_cycles);
        array("primitive_output_held_cycles_triangle_procedural_other", pmu.primitive_output_held_cycles);
        array("primitive_credit_wait_cycles_triangle_procedural_other", pmu.primitive_credit_wait_cycles);
        scalar("triangle_wait_all_procedural_cycles", pmu.triangle_wait_all_procedural);
        scalar("node_wait_all_busy_cycles", pmu.node_wait_all_busy);
        scalar("instance_accept", pmu.instance_accept);
        scalar("instance_result", pmu.instance_result);
        scalar("instance_compute_cycles", pmu.instance_compute_cycles);
        scalar("instance_output_held_cycles", pmu.instance_output_held_cycles);
        scalar("instance_credit_wait_cycles", pmu.instance_credit_wait_cycles);
        array("fetch_request_accept_by_role", pmu.fetch_request_accept);
        array("fetch_request_stall_cycles_by_role", pmu.fetch_request_stall_cycles);
        array("fetch_response_accept_by_role", pmu.fetch_response_accept);
        array("fetch_response_stall_cycles_by_role", pmu.fetch_response_stall_cycles);
        array("fetch_response_wait_cycles_by_role", pmu.fetch_response_wait_cycles);
        auto unsigned_array = [&](const char* name, const auto& values) {
            out << ",\"" << name << "\":[";
            for (size_t i = 0; i < values.size(); ++i) {
                if (i) out << ',';
                out << values[i];
            }
            out << ']';
        };
        unsigned_array("fetch_outstanding_at_end_by_role", pmu.fetch_outstanding);
        unsigned_array("fetch_outstanding_peak_by_role", pmu.fetch_outstanding_peak);
        scalar("fetch_unmatched_response", pmu.fetch_unmatched_response);
        scalar("fetch_outstanding_overflow", pmu.fetch_outstanding_overflow);
        array("memory_request_accept_by_role", pmu.memory_request_accept);
        array("memory_request_stall_cycles_by_role", pmu.memory_request_stall_cycles);
        array("commit_offer_accept_by_source", pmu.commit_offer_accept);
        array("commit_offer_stall_cycles_by_source", pmu.commit_offer_stall_cycles);
        scalar("commit_control_write_accept", pmu.commit_control_write_accept);
        scalar("commit_completion_accept", pmu.commit_completion_accept);
        scalar("private_publication_accept", pmu.private_publication_accept);
        scalar("private_publication_stall_cycles", pmu.private_publication_stall_cycles);
        scalar("boundary_publication_accept", pmu.boundary_publication_accept);
        scalar("boundary_publication_stall_cycles", pmu.boundary_publication_stall_cycles);
        scalar("publication_memory_request_accept", pmu.publication_memory_request_accept);
        scalar("publication_memory_request_stall_cycles", pmu.publication_memory_request_stall_cycles);
        scalar("publication_memory_response_accept", pmu.publication_memory_response_accept);
        scalar("publication_memory_response_stall_cycles", pmu.publication_memory_response_stall_cycles);
        scalar("publication_response_wait_cycles", pmu.publication_response_wait_cycles);
        out << ",\"publication_outstanding_at_end\":" << pmu.publication_outstanding;
        out << ",\"publication_outstanding_peak\":" << pmu.publication_outstanding_peak;
        scalar("publication_unmatched_response", pmu.publication_unmatched_response);
        scalar("publication_outstanding_overflow", pmu.publication_outstanding_overflow);
        scalar("private_ack_accept", pmu.private_ack_accept);
        scalar("private_ack_stall_cycles", pmu.private_ack_stall_cycles);
        scalar("boundary_ack_accept", pmu.boundary_ack_accept);
        scalar("boundary_ack_stall_cycles", pmu.boundary_ack_stall_cycles);
        scalar("scene_read_requests", pmu.scene_read_requests);
        out << ",\"scene_unique_lines\":" << pmu.scene_unique_lines.size();
        scalar("scene_repeated_line_requests", pmu.scene_repeated_line_requests);
        array("scene_reuse_distance_histogram", pmu.scene_reuse_distance_histogram);
        shadow_array("scene_shadow_hits", pmu.scene_shadow_caches,
                     [](const auto& cache) -> const auto& { return cache.rt_hits; });
        shadow_array("scene_shadow_misses", pmu.scene_shadow_caches,
                     [](const auto& cache) -> const auto& { return cache.rt_misses; });
        directory_array("scene_directory_requests", [](const auto& directory) -> const auto& {
            return directory.scene_requests;
        });
        directory_array("scene_directory_requested_memory_bytes", [](const auto& directory) -> const auto& {
            return directory.requested_memory_bytes;
        });
        directory_array("scene_directory_resident_active_hits", [](const auto& directory) -> const auto& {
            return directory.resident_active_hits;
        });
        directory_array("scene_directory_resident_retained_hits", [](const auto& directory) -> const auto& {
            return directory.resident_retained_hits;
        });
        directory_array("scene_directory_inflight_merge_hits", [](const auto& directory) -> const auto& {
            return directory.inflight_merge_hits;
        });
        directory_array("scene_directory_partial_resident_matches", [](const auto& directory) -> const auto& {
            return directory.partial_resident_matches;
        });
        directory_array("scene_directory_partial_filling_matches", [](const auto& directory) -> const auto& {
            return directory.partial_filling_matches;
        });
        directory_array("scene_directory_misses", [](const auto& directory) -> const auto& {
            return directory.misses;
        });
        directory_array("scene_directory_cross_target_resident_hits", [](const auto& directory) -> const auto& {
            return directory.cross_target_resident_hits;
        });
        directory_array("scene_directory_cross_target_merge_hits", [](const auto& directory) -> const auto& {
            return directory.cross_target_merge_hits;
        });
        directory_array("scene_directory_avoidable_memory_requests", [](const auto& directory) -> const auto& {
            return directory.avoidable_memory_requests;
        });
        directory_array("scene_directory_avoidable_memory_bytes", [](const auto& directory) -> const auto& {
            return directory.avoidable_memory_bytes;
        });
        directory_array("scene_directory_resident_overwrite_invalidations", [](const auto& directory) -> const auto& {
            return directory.resident_overwrite_invalidations;
        });
        directory_array("scene_directory_resident_issue_invalidations", [](const auto& directory) -> const auto& {
            return directory.resident_issue_invalidations;
        });
        directory_array("scene_directory_slot_owner_mismatch", [](const auto& directory) -> const auto& {
            return directory.slot_owner_mismatch;
        });
        directory_array("scene_directory_response_unmatched", [](const auto& directory) -> const auto& {
            return directory.response_unmatched;
        });
        directory_array("scene_directory_response_faults", [](const auto& directory) -> const auto& {
            return directory.response_faults;
        });
        directory_array("scene_directory_local_copy_enqueued", [](const auto& directory) -> const auto& {
            return directory.local_copy_enqueued;
        });
        directory_array("scene_directory_local_copy_completed", [](const auto& directory) -> const auto& {
            return directory.local_copy_completed;
        });
        directory_array("scene_directory_local_copy_completed_bytes", [](const auto& directory) -> const auto& {
            return directory.local_copy_completed_bytes;
        });
        directory_array("scene_directory_local_copy_response_conflict_cycles", [](const auto& directory) -> const auto& {
            return directory.local_copy_response_conflict_cycles;
        });
        directory_array("scene_directory_local_copy_queueing_cycles", [](const auto& directory) -> const auto& {
            return directory.local_copy_queueing_cycles;
        });
        directory_array("scene_directory_local_copy_canceled", [](const auto& directory) -> const auto& {
            return directory.local_copy_canceled;
        });
        directory_array("scene_directory_local_copy_canceled_bytes", [](const auto& directory) -> const auto& {
            return directory.local_copy_canceled_bytes;
        });
        directory_array("scene_directory_source_pin_conflicts", [](const auto& directory) -> const auto& {
            return directory.source_pin_conflicts;
        });
        directory_gauge("scene_directory_local_copy_queue_peak", [](const auto& directory) {
            return directory.local_copy_queue_peak;
        });
        directory_gauge("scene_directory_local_copy_queue_at_end", [](const auto& directory) {
            return directory.copy_jobs.size();
        });
        directory_gauge("scene_directory_pending_requests_at_end", [](const auto& directory) {
            return directory.pending_requests();
        });
        directory_gauge("scene_directory_resident_locations_at_end", [](const auto& directory) {
            return directory.resident_locations();
        });
        array("rt_l1d_read_hits_by_role", pmu.rt_l1d_read_hits_by_role);
        array("rt_l1d_read_misses_by_role", pmu.rt_l1d_read_misses_by_role);
        array("rt_l1d_write_hits_by_role", pmu.rt_l1d_write_hits_by_role);
        array("rt_l1d_write_misses_by_role", pmu.rt_l1d_write_misses_by_role);
        scalar("shared_shadow_rt_hits", pmu.shared_l1d_shadow.rt_hits);
        scalar("shared_shadow_rt_misses", pmu.shared_l1d_shadow.rt_misses);
        scalar("shared_shadow_lsu_hits", pmu.shared_l1d_shadow.lsu_hits);
        scalar("shared_shadow_lsu_misses", pmu.shared_l1d_shadow.lsu_misses);
        scalar("shared_shadow_rt_lines_evicted_by_lsu", pmu.shared_l1d_shadow.rt_lines_evicted_by_lsu);
        scalar("shared_shadow_lsu_lines_evicted_by_rt", pmu.shared_l1d_shadow.lsu_lines_evicted_by_rt);
        array("rt_l1d_physical_requests_by_role", pmu.rt_l1d_physical_requests_by_role);
        array("rt_l1d_classification_events_by_role", pmu.rt_l1d_classification_events_by_role);
        array("rt_l1d_first_classification_by_role", pmu.rt_l1d_first_classification_by_role);
        array("rt_l1d_first_classification_from_replay_by_role", pmu.rt_l1d_first_classification_from_replay_by_role);
        array("rt_l1d_first_classification_uncached_by_role", pmu.rt_l1d_first_classification_uncached_by_role);
        array("rt_l1d_response_without_classification_by_role", pmu.rt_l1d_response_without_classification_by_role);
        latency_array("logical_to_backend_latency_count_by_role", pmu.logical_to_backend_latency,
                      [](const auto& stats) { return stats.count.value; });
        latency_array("logical_to_backend_latency_total_cycles_by_role", pmu.logical_to_backend_latency,
                      [](const auto& stats) { return stats.total_cycles.value; });
        latency_array("logical_to_backend_latency_min_cycles_by_role", pmu.logical_to_backend_latency,
                      [](const auto& stats) { return stats.reported_min(); });
        latency_array("logical_to_backend_latency_max_cycles_by_role", pmu.logical_to_backend_latency,
                      [](const auto& stats) { return stats.max_cycles; });
        latency_histograms("logical_to_backend_latency_histogram_by_role", pmu.logical_to_backend_latency);
        latency_array("backend_response_latency_count_by_role", pmu.backend_response_latency,
                      [](const auto& stats) { return stats.count.value; });
        latency_array("backend_response_latency_total_cycles_by_role", pmu.backend_response_latency,
                      [](const auto& stats) { return stats.total_cycles.value; });
        latency_array("backend_response_latency_min_cycles_by_role", pmu.backend_response_latency,
                      [](const auto& stats) { return stats.reported_min(); });
        latency_array("backend_response_latency_max_cycles_by_role", pmu.backend_response_latency,
                      [](const auto& stats) { return stats.max_cycles; });
        latency_histograms("backend_response_latency_histogram_by_role", pmu.backend_response_latency);
        latency_array("end_to_end_response_latency_count_by_role", pmu.end_to_end_response_latency,
                      [](const auto& stats) { return stats.count.value; });
        latency_array("end_to_end_response_latency_total_cycles_by_role", pmu.end_to_end_response_latency,
                      [](const auto& stats) { return stats.total_cycles.value; });
        latency_array("end_to_end_response_latency_min_cycles_by_role", pmu.end_to_end_response_latency,
                      [](const auto& stats) { return stats.reported_min(); });
        latency_array("end_to_end_response_latency_max_cycles_by_role", pmu.end_to_end_response_latency,
                      [](const auto& stats) { return stats.max_cycles; });
        latency_histograms("end_to_end_response_latency_histogram_by_role", pmu.end_to_end_response_latency);
        scalar("memory_observer_request_mismatch", pmu.memory_observer_request_mismatch);
        scalar("memory_observer_response_mismatch", pmu.memory_observer_response_mismatch);
        scalar("l1d_classification_unmatched", pmu.l1d_classification_unmatched);
        out << ",\"logical_request_queue_at_end\":" << pmu.logical_requests.size();
        uint64_t backend_outstanding = 0;
        for (const auto& transaction : pmu.backend_transactions) backend_outstanding += transaction.valid;
        out << ",\"backend_observer_outstanding_at_end\":" << backend_outstanding;
        overflow |= pmu.fetch_outstanding_overflow.value != 0 || pmu.publication_outstanding_overflow.value != 0;
        out << ",\"overflow\":" << (overflow ? "true" : "false") << '}';
    }
    out << "]}\n";
    if (!out) logger->error("Failed to write RT PMU report {}", path);
}

ventus_rtlsim_pmu_t ventus_rtlsim_t::pmu_view() const {
    return {
        pmu_snapshot.num_sm,
        pmu_snapshot.has_dcache,
        pmu_snapshot.pipeline.data(),
        pmu_snapshot.inst_class.data(),
        pmu_snapshot.has_dcache ? pmu_snapshot.dcache.data() : nullptr,
    };
}

void ventus_rtlsim_t::update_pmu_watchdog() {
    if (config.hang_timeout == 0 || step_status.error || step_status.time_exceed || step_status.idle) {
        last_pmu_progress_time = contextp->time();
        last_pmu_progress_value = 0;
        return;
    }

    uint64_t progress = 0;
    uint64_t issued = 0;
    uint64_t mem_issued = 0;
    uint64_t dcache_req = 0;
    for (uint32_t i = 0; i < pmu_snapshot.num_sm; i++) {
        issued += pmu_snapshot.pipeline[i].total_scalar_issued + pmu_snapshot.pipeline[i].total_vector_issued;
        mem_issued += pmu_snapshot.inst_class[i].mem_issued;
        dcache_req += pmu_snapshot.dcache[i].total_req;
    }
    progress = issued + mem_issued + dcache_req;

    if (progress != last_pmu_progress_value) {
        last_pmu_progress_value = progress;
        last_pmu_progress_time = contextp->time();
        return;
    }

    const uint64_t idle_time = contextp->time() - last_pmu_progress_time;
    if (idle_time < config.hang_timeout) {
        return;
    }

    step_status.hang = true;
    step_status.error = true;
    logger->critical(
        "PMU watchdog detected HANG: no issue/memory progress for {} time units, time={}, issued={}, mem_issued={}, "
        "l1d_req={}",
        idle_time, contextp->time(), issued, mem_issued, dcache_req
    );
}

void ventus_rtlsim_t::destructor(bool snapshot_rollback_forcing) {
    uint64_t sim_end_time = contextp->time();
    bool need_rollback
        = snapshot_rollback_forcing || step_status.error || contextp->gotError() || contextp->gotFinish();

    // prints simulation result
    if (config.snapshot.enable && snapshots.is_child) { // This is the forked snapshot process
        if (need_rollback) {
            if (sim_end_time == snapshots.main_exit_time) {
                logger->info("SNAPSHOT exited at time {}, OK", sim_end_time);
            } else {
                logger->error(
                    "SNAPSHOT exited at time {}, which differs from the original process (time {})", sim_end_time,
                    snapshots.main_exit_time
                );
            }
        } else {
            logger->error(
                "SNAPSHOT finished NORMALLY at time {}, which differs from the original process", sim_end_time
            );
        }
    } else { // This is the main simulation process
        if (need_rollback) {
            logger->critical("Simulation exited ABNORMALLY at time {}", sim_end_time);
        } else {
            logger->info("Simulation finished in {} unit time", sim_end_time);
        }
    }

    if (!snapshots.is_child) {
        write_rt_pmu_sample(true);
        write_rt_pmu_report();
    }
    if (tfp)
        tfp->close();
    dut->final();                  // Final model cleanup
    contextp->statsPrintSummary(); // Final simulation summary

    // invoke snapshot if needed
    if (config.snapshot.enable && !snapshots.is_child && snapshots.children_pid.size() != 0 && need_rollback) {
        snapshot_rollback(sim_end_time); // Exec snapshot
    }
    // clear snapshots
    if (config.snapshot.enable && snapshots.is_child) {
        logger->info("SNAPSHOT process exit... wavefrom dumped as {}", config.snapshot.filename);
    } else {
        snapshot_kill_all(); // kill unused snapshots in the parent process
    }

    delete dut;
    delete cta;
    if (tfp)
        delete tfp;
    dut = nullptr;
    cta = nullptr;
    tfp = nullptr;
    delete contextp; // log system use this to get time
    contextp = nullptr;
    g_instances.erase(std::remove(g_instances.begin(), g_instances.end(), this), g_instances.end());
}

void ventus_rtlsim_t::dump_testcase_pmu_summary() {
    if (!dut || !contextp) {
        return;
    }
    need_perf_dump_summary = true;
    for (int i = 0; i < 4 && need_perf_dump_summary; i++) {
        step();
    }
    dut->io_perfDumpSummary = 0;
}

void ventus_rtlsim_t::snapshot_fork() {
    if (!config.snapshot.enable || snapshots.is_child)
        return;
    assert(dut && contextp);

    // delete oldest snapshot if needed
    if (snapshots.children_pid.size() >= config.snapshot.num_max) {
        pid_t oldest = snapshots.children_pid.back();
        kill(oldest, SIGKILL);
        waitpid(oldest, NULL, 0);
        snapshots.children_pid.pop_back();
    }
    // fork a new snapshot process
    // see https://verilator.org/guide/latest/connecting.html#process-level-clone-apis
    // see verilator/test_regress/t/t_wrapper_clone.cpp:48
    dut->prepareClone(); // prepareClone can be omitted if a little memory leak is ok
    pid_t child_pid = fork();
    dut->atClone(); // If prepareClone is omitted, call atClone() only in child process
    if (child_pid < 0) {
        logger->error("SNAPSHOT: failed to fork new child process");
        return;
    }
    if (child_pid != 0) { // for the original process
        snapshots.children_pid.push_front(child_pid);
        logger->info("SNAPSHOT created, pid={}", child_pid);
    } else { // for the fork-child snapshot process
        snapshots.is_child = true;
        // child process should exit when parent process exits
        if (prctl(PR_SET_PDEATHSIG, SIGKILL) == -1) {
            perror("prctl(PR_SET_PDEATHSIG)");
            std::exit(EXIT_FAILURE);
        }
        if (getppid() == 1) { // parent process already exited
            std::exit(EXIT_FAILURE);
        }
        // wait for main process
        sigset_t set, oldset;
        siginfo_t info;
        sigemptyset(&set);
        sigaddset(&set, SNAPSHOT_WAKEUP_SIGNAL);
        sigprocmask(SIG_BLOCK, &set, &oldset);   // Block SIG for using sigwait
        sigwaitinfo(&set, &info);                // Wait for snapshot-rollback
        sigprocmask(SIG_SETMASK, &oldset, NULL); // Change signal blocking mask back
        assert(info.si_signo == SNAPSHOT_WAKEUP_SIGNAL);
        // main process invoked snapshot rollback
        snapshots.main_exit_time = (uint64_t)(info.si_value.sival_ptr);
        logger->info(
            "SNAPSHOT is activated, sim_time = {}, origin process exited at time {}", contextp->time(),
            snapshots.main_exit_time
        );
        // create a new waveform dump file
        //  delete tfp;             // Cannot do this, or it will block the process
        //  (maybe because Vdut.fst was already closed in the parent process?)
        tfp = new VerilatedFstC(); // This will cause memory leak for once, but not serious. How to fix it?
        dut->trace(tfp, 99);
        if (config.snapshot.filename == NULL) {
            logger->error(
                "snapshot enabled but snapshot.fst filename is NULL, set to default: logs/ventus_rtlsim.snapshot.fst"
            );
            config.snapshot.filename = "logs/ventus_rtlsim.snapshot.fst";
        }
        tfp->open(config.snapshot.filename);
    }
}

void ventus_rtlsim_t::snapshot_rollback(uint64_t time) {
    if (!config.snapshot.enable || snapshots.is_child)
        return;
    if (snapshots.children_pid.empty()) {
        logger->error("No snapshot for rolling back. Where is the initial snapshot?");
        return;
    }
    assert(dut && contextp);

    logger->info(
        "SNAPSHOT rollback to {} time-unit ago, pid={}",
        time % config.snapshot.time_interval + (snapshots.children_pid.size() - 1) * config.snapshot.time_interval,
        snapshots.children_pid.front()
    );
    assert(sizeof(sigval_t) >= sizeof(contextp->time()));
    sigval_t sigval;
    sigval.sival_ptr = (void*)(contextp->time());

    pid_t child = snapshots.children_pid.back();     // Choose the oldest snapshot
    sigqueue(child, SNAPSHOT_WAKEUP_SIGNAL, sigval); // Activate the snapshot
    waitpid(child, NULL, 0);                         // Wait for snapshot finished
    snapshots.children_pid.pop_back();
}

void ventus_rtlsim_t::snapshot_kill_all() {
    while (!snapshots.children_pid.empty()) {
        pid_t child = snapshots.children_pid.back();
        kill(child, SIGKILL);
        waitpid(child, NULL, 0);
        snapshots.children_pid.pop_back();
    }
    logger->debug("All snapshot process are cleared, OK");
}

void ventus_rtlsim_t::waveform_dump() const {
    // snapshot child process always enables waveform dump
    bool is_snapshot = config.snapshot.enable && snapshots.is_child;
    if (!config.waveform.enable && !is_snapshot)
        return;

    assert(contextp && tfp);
    uint64_t time = contextp->time();
    if (is_snapshot || time >= config.waveform.time_begin && time < config.waveform.time_end) {
        tfp->dump(time);
    }
}

void ventus_rtlsim_t::dut_reset() const {
    assert(dut && contextp);
    contextp->time(0);
    dut->io_host_req_valid = 0;
    dut->io_host_rsp_ready = 0;
    dut->io_perfDump = 0;
    dut->io_perfDumpSummary = 0;
    dut->reset = 1;
    dut->clock = 0;
    dut->eval();
    waveform_dump();

    contextp->timeInc(HALF_CYCLE_TIME);
    dut->clock = 1;
    dut->eval();
    waveform_dump();

    contextp->timeInc(HALF_CYCLE_TIME);
    dut->clock = 0;
    dut->eval();
    waveform_dump();

    contextp->timeInc(HALF_CYCLE_TIME);
    dut->clock = 1;
    dut->eval();
    waveform_dump();

    contextp->timeInc(HALF_CYCLE_TIME);
    dut->clock = 0;
    dut->reset = 0;
    dut->eval();
    waveform_dump();
#ifdef ENABLE_GVM
    gvm_clear_global_trace_buffers();
#endif // ENABLE_GVM
    logger->trace("Hardware reset ok");
}
