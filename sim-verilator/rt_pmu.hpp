#pragma once

#include <array>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <deque>
#include <limits>
#include <unordered_map>
#include <unordered_set>
#include <vector>

// Simulation-only counters. No RTL state or public simulator ABI is added.
struct rt_pmu_counter_t {
    uint64_t value = 0;
    bool overflow = false;

    void add(uint64_t amount = 1) {
        if (amount > std::numeric_limits<uint64_t>::max() - value) {
            value = std::numeric_limits<uint64_t>::max();
            overflow = true;
        } else {
            value += amount;
        }
    }
    void sample(bool event) { if (event) add(); }
    void handshake(bool valid, bool ready) { sample(valid && ready); }
    void stall(bool valid, bool ready) { sample(valid && !ready); }
    void output_exit(unsigned before, unsigned after, unsigned output_state) {
        sample(before == output_state && after == 0);
    }
    void output_held(unsigned before, unsigned after, unsigned output_state) {
        sample(before == output_state && after == output_state);
    }
};

enum class rt_pmu_primitive_kind_t : unsigned { triangle, procedural, other, count };
constexpr unsigned rt_pmu_primitive_kind_count = static_cast<unsigned>(rt_pmu_primitive_kind_t::count);
constexpr unsigned rt_pmu_node_child_buckets = 5;
constexpr unsigned rt_pmu_memory_role_buckets = 6; // 0..4 plus invalid/other
constexpr unsigned rt_pmu_latency_buckets = 14;
constexpr unsigned rt_pmu_shadow_cache_count = 6;
constexpr unsigned rt_pmu_scene_directory_policy_count = 2;
constexpr unsigned rt_pmu_scene_target_count = 3;
constexpr unsigned rt_pmu_scene_max_slots = 32;
constexpr unsigned rt_pmu_scene_storage_kinds = 3;
constexpr uint64_t rt_pmu_scene_local_copy_latency = 3;

constexpr std::array<uint64_t, rt_pmu_latency_buckets> rt_pmu_histogram_upper_bounds = {
    1, 2, 4, 8, 16, 32, 64, 128, 256, 512, 1024, 4096, 16384,
    std::numeric_limits<uint64_t>::max(),
};

struct rt_pmu_shadow_cache_config_t {
    uint32_t capacity_bytes;
    uint32_t ways;
};

constexpr std::array<rt_pmu_shadow_cache_config_t, rt_pmu_shadow_cache_count>
    rt_pmu_shadow_cache_configs = {{{1024, 2}, {2048, 2}, {4096, 2},
                                    {8192, 2}, {16384, 4}, {32768, 4}}};

inline unsigned rt_pmu_memory_role(unsigned role) {
    return role < 5 ? role : 5;
}

inline unsigned rt_pmu_primitive_kind(uint64_t frontier_entry) {
    const unsigned leaf_kind = static_cast<unsigned>(frontier_entry & 7);
    return leaf_kind == 2 ? 0 : leaf_kind == 4 ? 1 : 2;
}

inline unsigned rt_pmu_node_children(const uint32_t* scene_words) {
    unsigned count = 0;
    for (unsigned child = 0; child < 4; ++child) {
        const uint32_t ref = scene_words[child];
        count += ref != 0xffffffffu && (ref & 7u) != 0;
    }
    return count;
}

inline unsigned rt_pmu_histogram_bucket(uint64_t value) {
    for (unsigned bucket = 0; bucket < rt_pmu_histogram_upper_bounds.size(); ++bucket) {
        if (value <= rt_pmu_histogram_upper_bounds[bucket]) return bucket;
    }
    return rt_pmu_histogram_upper_bounds.size() - 1;
}

struct rt_pmu_latency_stats_t {
    rt_pmu_counter_t count;
    rt_pmu_counter_t total_cycles;
    std::array<rt_pmu_counter_t, rt_pmu_latency_buckets> histogram{};
    uint64_t min_cycles = std::numeric_limits<uint64_t>::max();
    uint64_t max_cycles = 0;

    void record(uint64_t cycles) {
        count.add();
        total_cycles.add(cycles);
        histogram[rt_pmu_histogram_bucket(cycles)].add();
        if (cycles < min_cycles) min_cycles = cycles;
        if (cycles > max_cycles) max_cycles = cycles;
    }
    uint64_t reported_min() const { return count.value ? min_cycles : 0; }
};

struct rt_pmu_shadow_line_t {
    bool valid = false;
    bool filled_by_rt = false;
    uint64_t tag = 0;
    uint64_t last_use = 0;
};

/** Simulation-only LRU cache model. It predicts locality from the accepted
 * request stream; it is deliberately separate from the RTL L1D hit counters.
 */
struct rt_pmu_shadow_cache_t {
    uint32_t sets = 0;
    uint32_t ways = 0;
    uint64_t access_clock = 0;
    std::vector<rt_pmu_shadow_line_t> lines;
    rt_pmu_counter_t rt_hits;
    rt_pmu_counter_t rt_misses;
    rt_pmu_counter_t lsu_hits;
    rt_pmu_counter_t lsu_misses;
    rt_pmu_counter_t rt_lines_evicted_by_lsu;
    rt_pmu_counter_t lsu_lines_evicted_by_rt;

    void configure(uint32_t capacity_bytes, uint32_t associativity) {
        constexpr uint32_t line_bytes = 128;
        ways = associativity;
        sets = capacity_bytes / line_bytes / associativity;
        lines.assign(static_cast<std::size_t>(sets) * ways, {});
    }

    bool access(uint64_t line_address, bool requester_is_rt) {
        if (!sets || !ways) return false;
        ++access_clock;
        const uint64_t set = line_address % sets;
        const uint64_t tag = line_address / sets;
        const std::size_t base = static_cast<std::size_t>(set) * ways;
        std::size_t victim = base;
        for (uint32_t way = 0; way < ways; ++way) {
            auto& line = lines[base + way];
            if (line.valid && line.tag == tag) {
                line.last_use = access_clock;
                (requester_is_rt ? rt_hits : lsu_hits).add();
                return true;
            }
            if (!line.valid || (lines[victim].valid && line.last_use < lines[victim].last_use))
                victim = base + way;
        }
        (requester_is_rt ? rt_misses : lsu_misses).add();
        auto& line = lines[victim];
        if (line.valid && line.filled_by_rt && !requester_is_rt)
            rt_lines_evicted_by_lsu.add();
        if (line.valid && !line.filled_by_rt && requester_is_rt)
            lsu_lines_evicted_by_rt.add();
        line.valid = true;
        line.filled_by_rt = requester_is_rt;
        line.tag = tag;
        line.last_use = access_clock;
        return false;
    }
};

/** Counterfactual tag-only directory over the operand-slot payload arrays.
 *
 * This model never drives RTL. It observes the current request/response and
 * slot-lifecycle trace, treats the existing target-local payload registers as
 * a distributed data array, and predicts requests that a directory could
 * avoid. The active-only policy invalidates data at unit issue. The retained
 * policy keeps it until the same target/slot is reserved again.
 */
struct rt_pmu_scene_slot_directory_t {
    enum class request_class_t : unsigned { miss, resident, filling };
    enum class storage_t : unsigned { primary, staged_first, auxiliary, none };

    struct slot_t {
        bool valid = false;
        bool active = false;
        unsigned owner = 0;
        uint64_t generation = 0;
    };
    struct location_t {
        bool valid = false;
        uint64_t line = 0;
        unsigned sectors = 0;
        uint64_t generation = 0;
    };
    struct request_t {
        bool response_seen = false;
        bool copy_enqueued = false;
        bool storable = false;
        request_class_t classification = request_class_t::miss;
        uint64_t id = 0;
        uint64_t merge_leader_id = 0;
        uint64_t line = 0;
        uint64_t generation = 0;
        unsigned role = 0;
        unsigned target = 0;
        unsigned slot = 0;
        unsigned owner = 0;
        unsigned sectors = 0;
        unsigned storage = static_cast<unsigned>(storage_t::none);
    };
    struct copy_job_t {
        uint64_t ready_cycle = 0;
        uint64_t line = 0;
        uint64_t destination_generation = 0;
        uint64_t source_generation = 0;
        unsigned destination_target = 0;
        unsigned destination_slot = 0;
        unsigned destination_owner = 0;
        unsigned destination_storage = static_cast<unsigned>(storage_t::none);
        unsigned sectors = 0;
        unsigned source_location = 0;
        bool source_required = false;
    };

    bool retain_after_issue = false;
    uint64_t next_request_id = 1;
    std::array<std::array<slot_t, rt_pmu_scene_max_slots>, rt_pmu_scene_target_count> slots{};
    std::array<location_t, rt_pmu_scene_target_count * rt_pmu_scene_max_slots *
        rt_pmu_scene_storage_kinds> locations{};
    std::vector<request_t> requests;
    std::deque<copy_job_t> copy_jobs;

    rt_pmu_counter_t scene_requests;
    rt_pmu_counter_t requested_memory_bytes;
    rt_pmu_counter_t resident_active_hits;
    rt_pmu_counter_t resident_retained_hits;
    rt_pmu_counter_t inflight_merge_hits;
    rt_pmu_counter_t partial_resident_matches;
    rt_pmu_counter_t partial_filling_matches;
    rt_pmu_counter_t misses;
    rt_pmu_counter_t cross_target_resident_hits;
    rt_pmu_counter_t cross_target_merge_hits;
    rt_pmu_counter_t avoidable_memory_requests;
    rt_pmu_counter_t avoidable_memory_bytes;
    rt_pmu_counter_t resident_overwrite_invalidations;
    rt_pmu_counter_t resident_issue_invalidations;
    rt_pmu_counter_t slot_owner_mismatch;
    rt_pmu_counter_t response_unmatched;
    rt_pmu_counter_t response_faults;
    rt_pmu_counter_t local_copy_enqueued;
    rt_pmu_counter_t local_copy_completed;
    rt_pmu_counter_t local_copy_completed_bytes;
    rt_pmu_counter_t local_copy_response_conflict_cycles;
    rt_pmu_counter_t local_copy_queueing_cycles;
    rt_pmu_counter_t local_copy_canceled;
    rt_pmu_counter_t local_copy_canceled_bytes;
    rt_pmu_counter_t source_pin_conflicts;
    uint64_t local_copy_queue_peak = 0;

    explicit rt_pmu_scene_slot_directory_t(bool retain = false)
        : retain_after_issue(retain) {}

    static unsigned location_index(unsigned target, unsigned slot, unsigned storage) {
        return (target * rt_pmu_scene_max_slots + slot) * rt_pmu_scene_storage_kinds + storage;
    }

    static unsigned storage_for(bool staged, bool tail, bool auxiliary) {
        if (auxiliary) return static_cast<unsigned>(storage_t::auxiliary);
        if (staged) return tail ? static_cast<unsigned>(storage_t::none)
                                : static_cast<unsigned>(storage_t::staged_first);
        return static_cast<unsigned>(storage_t::primary);
    }

    uint64_t pending_requests() const {
        uint64_t count = 0;
        for (const auto& request : requests) count += !request.response_seen;
        return count;
    }

    uint64_t resident_locations() const {
        uint64_t count = 0;
        for (const auto& location : locations) count += location.valid;
        return count;
    }

    bool source_is_live(const copy_job_t& job) const {
        if (!job.source_required || job.source_location >= locations.size()) return true;
        const auto& source = locations[job.source_location];
        return source.valid && source.line == job.line &&
               source.generation == job.source_generation &&
               (source.sectors & job.sectors) == job.sectors;
    }

    bool destination_is_live(const copy_job_t& job) const {
        if (job.destination_target >= rt_pmu_scene_target_count ||
            job.destination_slot >= rt_pmu_scene_max_slots) return false;
        const auto& destination = slots[job.destination_target][job.destination_slot];
        return destination.valid && destination.active &&
               destination.owner == job.destination_owner &&
               destination.generation == job.destination_generation;
    }

    bool install(unsigned target, unsigned slot, unsigned owner, uint64_t generation,
                 unsigned storage, uint64_t line, unsigned sectors,
                 bool require_active = true) {
        if (target >= rt_pmu_scene_target_count || slot >= rt_pmu_scene_max_slots ||
            storage >= rt_pmu_scene_storage_kinds || !sectors) return false;
        const auto& destination = slots[target][slot];
        if (!destination.valid || (require_active && !destination.active) ||
            destination.owner != owner || destination.generation != generation)
            return false;
        auto& location = locations[location_index(target, slot, storage)];
        if (location.valid && (location.line != line || location.sectors != sectors))
            resident_overwrite_invalidations.add();
        location.valid = true;
        location.line = line;
        location.sectors = sectors & 0xfU;
        location.generation = generation;
        return true;
    }

    void reserve(unsigned target, unsigned slot, unsigned owner) {
        if (target >= rt_pmu_scene_target_count || slot >= rt_pmu_scene_max_slots) {
            slot_owner_mismatch.add();
            return;
        }
        bool pinned = false;
        for (unsigned storage = 0; storage < rt_pmu_scene_storage_kinds; ++storage) {
            const unsigned index = location_index(target, slot, storage);
            for (const auto& job : copy_jobs)
                pinned |= job.source_required && job.source_location == index;
            auto& location = locations[index];
            if (location.valid) resident_overwrite_invalidations.add();
            location.valid = false;
        }
        source_pin_conflicts.sample(pinned);
        auto& destination = slots[target][slot];
        destination.valid = true;
        destination.active = true;
        destination.owner = owner;
        ++destination.generation;
    }

    void issue(unsigned target, unsigned owner) {
        if (target >= rt_pmu_scene_target_count) return;
        for (unsigned slot = 0; slot < rt_pmu_scene_max_slots; ++slot) {
            auto& state = slots[target][slot];
            if (!state.valid || !state.active || state.owner != owner) continue;
            state.active = false;
            if (!retain_after_issue) {
                for (unsigned storage = 0; storage < rt_pmu_scene_storage_kinds; ++storage) {
                    auto& location = locations[location_index(target, slot, storage)];
                    if (location.valid) resident_issue_invalidations.add();
                    location.valid = false;
                }
            }
            return;
        }
        slot_owner_mismatch.add();
    }

    void enqueue_copy(const request_t& request, uint64_t ready_cycle,
                      unsigned source_location = 0, bool source_required = false) {
        copy_job_t job;
        job.ready_cycle = ready_cycle;
        job.line = request.line;
        job.destination_generation = request.generation;
        job.destination_target = request.target;
        job.destination_slot = request.slot;
        job.destination_owner = request.owner;
        job.destination_storage = request.storage;
        job.sectors = request.sectors;
        job.source_location = source_location;
        job.source_required = source_required;
        if (source_required && source_location < locations.size())
            job.source_generation = locations[source_location].generation;
        copy_jobs.push_back(job);
        local_copy_enqueued.add();
        if (copy_jobs.size() > local_copy_queue_peak) local_copy_queue_peak = copy_jobs.size();
    }

    void tick(uint64_t cycle, bool response_port_busy) {
        if (copy_jobs.empty() || copy_jobs.front().ready_cycle > cycle) return;
        if (response_port_busy) {
            local_copy_response_conflict_cycles.add();
            return;
        }
        auto job = copy_jobs.front();
        copy_jobs.pop_front();
        if (!source_is_live(job) || !destination_is_live(job)) {
            local_copy_canceled.add();
            local_copy_canceled_bytes.add(std::popcount(job.sectors) * 32U);
        } else {
            if (job.destination_storage < rt_pmu_scene_storage_kinds)
                install(job.destination_target, job.destination_slot,
                        job.destination_owner, job.destination_generation,
                        job.destination_storage, job.line, job.sectors, true);
            local_copy_completed.add();
            local_copy_completed_bytes.add(std::popcount(job.sectors) * 32U);
        }
        if (!copy_jobs.empty() && copy_jobs.front().ready_cycle <= cycle)
            local_copy_queueing_cycles.add();
    }

    void request(uint64_t cycle, unsigned role, unsigned target, unsigned slot,
                 unsigned owner, uint32_t block_address, unsigned sectors,
                 bool staged, bool tail, bool auxiliary) {
        scene_requests.add();
        requested_memory_bytes.add(std::popcount(sectors & 0xfU) * 32U);
        request_t request;
        request.id = next_request_id++;
        request.role = role;
        request.target = target;
        request.slot = slot;
        request.owner = owner;
        request.line = block_address >> 7;
        request.sectors = sectors & 0xfU;
        request.storage = storage_for(staged, tail, auxiliary);
        request.storable = request.storage < rt_pmu_scene_storage_kinds;
        if (target >= rt_pmu_scene_target_count || slot >= rt_pmu_scene_max_slots ||
            !slots[target][slot].valid || !slots[target][slot].active ||
            slots[target][slot].owner != owner) {
            slot_owner_mismatch.add();
        } else {
            request.generation = slots[target][slot].generation;
        }

        int resident = -1;
        unsigned resident_union = 0;
        for (unsigned index = 0; index < locations.size(); ++index) {
            const auto& location = locations[index];
            if (!location.valid || location.line != request.line) continue;
            resident_union |= location.sectors;
            if ((location.sectors & request.sectors) != request.sectors) continue;
            const unsigned source_target = index /
                (rt_pmu_scene_max_slots * rt_pmu_scene_storage_kinds);
            const unsigned source_slot = (index / rt_pmu_scene_storage_kinds) %
                rt_pmu_scene_max_slots;
            const bool source_active = slots[source_target][source_slot].active;
            if (resident < 0 || source_active) resident = static_cast<int>(index);
            if (source_active) break;
        }

        if (resident >= 0) {
            request.classification = request_class_t::resident;
            const unsigned source_index = static_cast<unsigned>(resident);
            const unsigned source_target = source_index /
                (rt_pmu_scene_max_slots * rt_pmu_scene_storage_kinds);
            const unsigned source_slot = (source_index / rt_pmu_scene_storage_kinds) %
                rt_pmu_scene_max_slots;
            const bool source_active = slots[source_target][source_slot].active;
            (source_active ? resident_active_hits : resident_retained_hits).add();
            cross_target_resident_hits.sample(source_target != target);
            avoidable_memory_requests.add();
            avoidable_memory_bytes.add(std::popcount(request.sectors) * 32U);
            enqueue_copy(request, cycle + rt_pmu_scene_local_copy_latency,
                         source_index, true);
            request.copy_enqueued = true;
        } else {
            partial_resident_matches.sample((resident_union & request.sectors) != 0);
            int filling = -1;
            unsigned filling_union = 0;
            for (unsigned index = 0; index < requests.size(); ++index) {
                const auto& older = requests[index];
                if (older.response_seen || older.classification != request_class_t::miss ||
                    older.line != request.line) continue;
                filling_union |= older.sectors;
                if ((older.sectors & request.sectors) == request.sectors) {
                    filling = static_cast<int>(index);
                    break;
                }
            }
            if (filling >= 0) {
                const auto& leader = requests[static_cast<unsigned>(filling)];
                request.classification = request_class_t::filling;
                request.merge_leader_id = leader.id;
                inflight_merge_hits.add();
                cross_target_merge_hits.sample(leader.target != target);
                avoidable_memory_requests.add();
                avoidable_memory_bytes.add(std::popcount(request.sectors) * 32U);
            } else {
                partial_filling_matches.sample((filling_union & request.sectors) != 0);
                misses.add();
            }
        }
        requests.push_back(request);
    }

    void response(uint64_t cycle, unsigned role, unsigned owner, unsigned slot,
                  unsigned sectors, bool access_fault) {
        request_t* response_request = nullptr;
        for (auto& request : requests) {
            if (!request.response_seen && request.role == role && request.owner == owner &&
                request.slot == slot) {
                response_request = &request;
                break;
            }
        }
        if (!response_request) {
            response_unmatched.add();
            return;
        }
        response_request->response_seen = true;
        response_faults.sample(access_fault);
        if (access_fault) return;

        if (response_request->storable) {
            install(response_request->target, response_request->slot,
                    response_request->owner, response_request->generation,
                    response_request->storage, response_request->line,
                    sectors & response_request->sectors, true);
        }
        if (response_request->classification != request_class_t::miss) return;
        for (auto& waiter : requests) {
            if (waiter.copy_enqueued || waiter.merge_leader_id != response_request->id)
                continue;
            enqueue_copy(waiter, cycle + rt_pmu_scene_local_copy_latency);
            waiter.copy_enqueued = true;
        }
    }
};

struct rt_pmu_request_meta_t {
    bool valid = false;
    unsigned role = 0;
    uint32_t block_address = 0;
    bool access_shared = false;
    bool is_write = false;
    uint64_t logical_cycle = 0;
    uint64_t backend_cycle = 0;
    bool l1d_classification_seen = false;
};

struct rt_pmu_sm_t {
    rt_pmu_counter_t cycles;
    std::array<rt_pmu_counter_t, rt_pmu_node_child_buckets> node_accept{};
    std::array<rt_pmu_counter_t, rt_pmu_node_child_buckets> node_result{};
    std::array<rt_pmu_counter_t, rt_pmu_node_child_buckets> node_compute_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_node_child_buckets> node_output_held_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_node_child_buckets> node_credit_wait_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_primitive_kind_count> primitive_accept{};
    std::array<rt_pmu_counter_t, rt_pmu_primitive_kind_count> primitive_result{};
    std::array<rt_pmu_counter_t, rt_pmu_primitive_kind_count> primitive_compute_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_primitive_kind_count> primitive_output_held_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_primitive_kind_count> primitive_credit_wait_cycles{};
    rt_pmu_counter_t triangle_wait_all_procedural;
    rt_pmu_counter_t node_wait_all_busy;
    rt_pmu_counter_t instance_accept;
    rt_pmu_counter_t instance_result;
    rt_pmu_counter_t instance_compute_cycles;
    rt_pmu_counter_t instance_output_held_cycles;
    rt_pmu_counter_t instance_credit_wait_cycles;
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> fetch_request_accept{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> fetch_request_stall_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> fetch_response_accept{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> fetch_response_stall_cycles{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> fetch_response_wait_cycles{};
    std::array<uint64_t, rt_pmu_memory_role_buckets> fetch_outstanding{};
    std::array<uint64_t, rt_pmu_memory_role_buckets> fetch_outstanding_peak{};
    rt_pmu_counter_t fetch_unmatched_response;
    rt_pmu_counter_t fetch_outstanding_overflow;
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> memory_request_accept{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> memory_request_stall_cycles{};
    std::array<rt_pmu_counter_t, 8> commit_offer_accept{};
    std::array<rt_pmu_counter_t, 8> commit_offer_stall_cycles{};
    rt_pmu_counter_t commit_control_write_accept;
    rt_pmu_counter_t commit_completion_accept;
    rt_pmu_counter_t private_publication_accept;
    rt_pmu_counter_t private_publication_stall_cycles;
    rt_pmu_counter_t boundary_publication_accept;
    rt_pmu_counter_t boundary_publication_stall_cycles;
    rt_pmu_counter_t publication_memory_request_accept;
    rt_pmu_counter_t publication_memory_request_stall_cycles;
    rt_pmu_counter_t publication_memory_response_accept;
    rt_pmu_counter_t publication_memory_response_stall_cycles;
    rt_pmu_counter_t publication_response_wait_cycles;
    uint64_t publication_outstanding = 0;
    uint64_t publication_outstanding_peak = 0;
    rt_pmu_counter_t publication_unmatched_response;
    rt_pmu_counter_t publication_outstanding_overflow;
    rt_pmu_counter_t private_ack_accept;
    rt_pmu_counter_t private_ack_stall_cycles;
    rt_pmu_counter_t boundary_ack_accept;
    rt_pmu_counter_t boundary_ack_stall_cycles;
    rt_pmu_counter_t scene_read_requests;
    rt_pmu_counter_t scene_repeated_line_requests;
    std::unordered_set<uint32_t> scene_unique_lines;
    std::unordered_map<uint32_t, uint64_t> scene_last_reference;
    std::array<rt_pmu_counter_t, rt_pmu_latency_buckets> scene_reuse_distance_histogram{};
    uint64_t scene_reference_sequence = 0;
    std::array<rt_pmu_shadow_cache_t, rt_pmu_shadow_cache_count> scene_shadow_caches{};
    std::array<rt_pmu_scene_slot_directory_t,
        rt_pmu_scene_directory_policy_count> scene_slot_directories{
            rt_pmu_scene_slot_directory_t(false),
            rt_pmu_scene_slot_directory_t(true)};
    rt_pmu_shadow_cache_t shared_l1d_shadow;
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_physical_requests_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_classification_events_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_first_classification_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_first_classification_from_replay_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_first_classification_uncached_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_response_without_classification_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_read_hits_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_read_misses_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_write_hits_by_role{};
    std::array<rt_pmu_counter_t, rt_pmu_memory_role_buckets> rt_l1d_write_misses_by_role{};
    std::array<rt_pmu_latency_stats_t, rt_pmu_memory_role_buckets> logical_to_backend_latency{};
    std::array<rt_pmu_latency_stats_t, rt_pmu_memory_role_buckets> backend_response_latency{};
    std::array<rt_pmu_latency_stats_t, rt_pmu_memory_role_buckets> end_to_end_response_latency{};
    std::deque<rt_pmu_request_meta_t> logical_requests;
    std::vector<rt_pmu_request_meta_t> backend_transactions;
    rt_pmu_counter_t memory_observer_request_mismatch;
    rt_pmu_counter_t memory_observer_response_mismatch;
    rt_pmu_counter_t l1d_classification_unmatched;
    std::vector<unsigned> pre_node_state;
    std::vector<unsigned> pre_node_children;
    std::vector<unsigned> node_owner_children;
    std::vector<unsigned> pre_primitive_state;
    std::vector<unsigned> pre_primitive_kind;
    unsigned pre_instance_state = 0;

    rt_pmu_sm_t() {
        for (unsigned i = 0; i < scene_shadow_caches.size(); ++i) {
            const auto config = rt_pmu_shadow_cache_configs[i];
            scene_shadow_caches[i].configure(config.capacity_bytes, config.ways);
        }
        // Match the current Ventus L1D geometry: 32 sets x 2 ways x 128 B.
        shared_l1d_shadow.configure(8192, 2);
    }

    void observe_logical_memory_request(unsigned raw_role, uint32_t block_address,
                                        bool access_shared, bool is_write) {
        const unsigned role = rt_pmu_memory_role(raw_role);
        rt_pmu_request_meta_t meta;
        meta.valid = true;
        meta.role = role;
        meta.block_address = block_address;
        meta.access_shared = access_shared;
        meta.is_write = is_write;
        meta.logical_cycle = cycles.value;
        logical_requests.push_back(meta);

        // Scene requests are immutable, 128-byte-aligned global reads and are
        // the stream relevant to a possible dedicated RT/BVH cache.
        if (role == 1 && !access_shared && !is_write) {
            const uint32_t line = block_address >> 7;
            scene_read_requests.add();
            ++scene_reference_sequence;
            scene_unique_lines.insert(line);
            auto previous = scene_last_reference.find(line);
            if (previous != scene_last_reference.end()) {
                scene_repeated_line_requests.add();
                const uint64_t distance = scene_reference_sequence - previous->second;
                scene_reuse_distance_histogram[rt_pmu_histogram_bucket(distance)].add();
            }
            scene_last_reference[line] = scene_reference_sequence;
            for (auto& cache : scene_shadow_caches) cache.access(line, true);
        }
    }

    void observe_scene_slot_reservation(unsigned target, unsigned slot, unsigned owner) {
        for (auto& directory : scene_slot_directories)
            directory.reserve(target, slot, owner);
    }

    void observe_scene_slot_issue(unsigned target, unsigned owner) {
        for (auto& directory : scene_slot_directories)
            directory.issue(target, owner);
    }

    void observe_scene_slot_request(unsigned role, unsigned target, unsigned slot,
                                    unsigned owner, uint32_t block_address,
                                    unsigned sectors, bool staged, bool tail,
                                    bool auxiliary) {
        for (auto& directory : scene_slot_directories)
            directory.request(cycles.value, role, target, slot, owner, block_address,
                              sectors, staged, tail, auxiliary);
    }

    void observe_scene_slot_response(unsigned role, unsigned owner, unsigned slot,
                                     unsigned sectors, bool access_fault) {
        for (auto& directory : scene_slot_directories)
            directory.response(cycles.value, role, owner, slot, sectors, access_fault);
    }

    void tick_scene_slot_directories(bool response_port_busy) {
        for (auto& directory : scene_slot_directories)
            directory.tick(cycles.value, response_port_busy);
    }

    void observe_backend_memory_request(unsigned transaction_id, uint32_t block_address,
                                        bool access_shared, bool is_write) {
        if (transaction_id >= backend_transactions.size() || logical_requests.empty()) {
            memory_observer_request_mismatch.add();
            return;
        }
        auto meta = logical_requests.front();
        logical_requests.pop_front();
        if (meta.block_address != block_address || meta.access_shared != access_shared ||
            meta.is_write != is_write || backend_transactions[transaction_id].valid) {
            memory_observer_request_mismatch.add();
        }
        meta.backend_cycle = cycles.value;
        logical_to_backend_latency[meta.role].record(meta.backend_cycle - meta.logical_cycle);
        backend_transactions[transaction_id] = meta;
    }

    void observe_backend_memory_response(unsigned transaction_id) {
        if (transaction_id >= backend_transactions.size() ||
            !backend_transactions[transaction_id].valid) {
            memory_observer_response_mismatch.add();
            return;
        }
        const auto meta = backend_transactions[transaction_id];
        if (!meta.access_shared && !meta.l1d_classification_seen)
            rt_l1d_response_without_classification_by_role[meta.role].add();
        backend_response_latency[meta.role].record(cycles.value - meta.backend_cycle);
        end_to_end_response_latency[meta.role].record(cycles.value - meta.logical_cycle);
        backend_transactions[transaction_id].valid = false;
    }

    void observe_physical_l1d_request(bool requester_is_rt, unsigned transaction_id,
                                      uint64_t line_address) {
        shared_l1d_shadow.access(line_address, requester_is_rt);
        if (!requester_is_rt) return;
        if (transaction_id >= backend_transactions.size() ||
            !backend_transactions[transaction_id].valid) {
            l1d_classification_unmatched.add();
            return;
        }
        rt_l1d_physical_requests_by_role[backend_transactions[transaction_id].role].add();
    }

    void observe_actual_l1d_classification(unsigned transaction_id, bool from_replay,
                                           bool uncached, bool is_read, bool is_write,
                                           bool hit) {
        if (transaction_id >= backend_transactions.size() ||
            !backend_transactions[transaction_id].valid) {
            l1d_classification_unmatched.add();
            return;
        }
        auto& transaction = backend_transactions[transaction_id];
        const unsigned role = transaction.role;
        rt_l1d_classification_events_by_role[role].add();
        if (!transaction.l1d_classification_seen) {
            rt_l1d_first_classification_by_role[role].add();
            rt_l1d_first_classification_from_replay_by_role[role].sample(from_replay);
            rt_l1d_first_classification_uncached_by_role[role].sample(uncached);
            transaction.l1d_classification_seen = true;
        }
        if (from_replay || uncached) return;
        if (is_read) (hit ? rt_l1d_read_hits_by_role : rt_l1d_read_misses_by_role)[role].add();
        if (is_write) (hit ? rt_l1d_write_hits_by_role : rt_l1d_write_misses_by_role)[role].add();
    }

    void sample_response_wait() {
        for (unsigned role = 0; role < rt_pmu_memory_role_buckets; ++role) {
            fetch_response_wait_cycles[role].sample(fetch_outstanding[role] != 0);
        }
        publication_response_wait_cycles.sample(publication_outstanding != 0);
    }
    void fetch_request(unsigned role) {
        auto& outstanding = fetch_outstanding[role];
        if (outstanding == std::numeric_limits<uint64_t>::max()) {
            fetch_outstanding_overflow.add();
        } else {
            ++outstanding;
        }
        if (outstanding > fetch_outstanding_peak[role]) fetch_outstanding_peak[role] = outstanding;
    }
    void fetch_response(unsigned role) {
        auto& outstanding = fetch_outstanding[role];
        if (outstanding) --outstanding;
        else fetch_unmatched_response.add();
    }
    void publication_request() {
        if (publication_outstanding == std::numeric_limits<uint64_t>::max()) {
            publication_outstanding_overflow.add();
        } else {
            ++publication_outstanding;
        }
        if (publication_outstanding > publication_outstanding_peak) {
            publication_outstanding_peak = publication_outstanding;
        }
    }
    void publication_response() {
        if (publication_outstanding) --publication_outstanding;
        else publication_unmatched_response.add();
    }
};
