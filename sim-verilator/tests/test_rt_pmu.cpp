#include "../rt_pmu.hpp"
#include <cassert>
#include <cstdint>
#include <limits>

int main() {
    rt_pmu_counter_t counter;
    counter.sample(false);
    assert(counter.value == 0);
    counter.sample(true);
    assert(counter.value == 1);
    counter.add(std::numeric_limits<uint64_t>::max() - 1);
    assert(counter.value == std::numeric_limits<uint64_t>::max());
    assert(!counter.overflow);
    counter.add();
    assert(counter.value == std::numeric_limits<uint64_t>::max());
    assert(counter.overflow);

    assert(rt_pmu_primitive_kind(2) == 0);
    assert(rt_pmu_primitive_kind(4) == 1);
    assert(rt_pmu_primitive_kind(0) == 2);
    const uint32_t refs[] = {2, 4, 0xffffffffu, 8};
    assert(rt_pmu_node_children(refs) == 2);

    rt_pmu_counter_t result;
    rt_pmu_counter_t held;
    for (unsigned cycle = 0; cycle < 3; ++cycle) {
        result.handshake(true, false);
        held.stall(true, false);
    }
    result.handshake(true, true);
    held.stall(true, true);
    assert(result.value == 1 && held.value == 3);

    rt_pmu_counter_t state_result;
    rt_pmu_counter_t state_held;
    for (unsigned cycle = 0; cycle < 3; ++cycle) {
        state_result.output_exit(5, 5, 5);
        state_held.output_held(5, 5, 5);
    }
    state_result.output_exit(5, 0, 5);
    state_held.output_held(5, 0, 5);
    assert(state_result.value == 1 && state_held.value == 3);

    rt_pmu_sm_t pmu;
    pmu.fetch_request(1);
    pmu.fetch_request(1);
    pmu.publication_request();
    for (unsigned cycle = 0; cycle < 3; ++cycle) pmu.sample_response_wait();
    assert(pmu.fetch_response_wait_cycles[1].value == 3);
    assert(pmu.publication_response_wait_cycles.value == 3);
    assert(pmu.fetch_outstanding_peak[1] == 2);
    pmu.fetch_response(1);
    pmu.fetch_response(1);
    pmu.fetch_response(1);
    pmu.publication_response();
    pmu.publication_response();
    assert(pmu.fetch_outstanding[1] == 0 && pmu.fetch_unmatched_response.value == 1);
    assert(pmu.publication_outstanding == 0 && pmu.publication_unmatched_response.value == 1);

    assert(rt_pmu_histogram_bucket(0) == 0);
    assert(rt_pmu_histogram_bucket(1) == 0);
    assert(rt_pmu_histogram_bucket(2) == 1);
    assert(rt_pmu_histogram_bucket(3) == 2);
    assert(rt_pmu_histogram_bucket(std::numeric_limits<uint64_t>::max()) ==
           rt_pmu_latency_buckets - 1);
    rt_pmu_latency_stats_t latency;
    latency.record(0);
    latency.record(3);
    latency.record(17);
    assert(latency.count.value == 3);
    assert(latency.total_cycles.value == 20);
    assert(latency.reported_min() == 0);
    assert(latency.max_cycles == 17);
    assert(latency.histogram[0].value == 1);
    assert(latency.histogram[2].value == 1);
    assert(latency.histogram[5].value == 1);

    rt_pmu_shadow_cache_t shadow;
    shadow.configure(256, 1); // Two direct-mapped 128-byte lines.
    assert(!shadow.access(0, true));
    assert(shadow.access(0, true));
    assert(!shadow.access(2, false));
    assert(shadow.rt_misses.value == 1 && shadow.rt_hits.value == 1);
    assert(shadow.lsu_misses.value == 1 && shadow.lsu_hits.value == 0);
    assert(shadow.rt_lines_evicted_by_lsu.value == 1);

    rt_pmu_sm_t memory_pmu;
    memory_pmu.backend_transactions.resize(4);
    memory_pmu.cycles.value = 10;
    memory_pmu.observe_logical_memory_request(1, 0x1000, false, false);
    memory_pmu.cycles.value = 12;
    memory_pmu.observe_backend_memory_request(2, 0x1000, false, false);
    memory_pmu.observe_physical_l1d_request(true, 2, 0x1000 >> 7);
    memory_pmu.observe_actual_l1d_classification(2, false, false, true, false, true);
    memory_pmu.cycles.value = 21;
    memory_pmu.observe_backend_memory_response(2);
    assert(memory_pmu.logical_to_backend_latency[1].count.value == 1);
    assert(memory_pmu.logical_to_backend_latency[1].total_cycles.value == 2);
    assert(memory_pmu.backend_response_latency[1].total_cycles.value == 9);
    assert(memory_pmu.end_to_end_response_latency[1].total_cycles.value == 11);
    assert(memory_pmu.rt_l1d_read_hits_by_role[1].value == 1);
    assert(memory_pmu.rt_l1d_physical_requests_by_role[1].value == 1);
    assert(memory_pmu.rt_l1d_classification_events_by_role[1].value == 1);
    assert(memory_pmu.rt_l1d_first_classification_by_role[1].value == 1);
    assert(memory_pmu.rt_l1d_first_classification_from_replay_by_role[1].value == 0);
    assert(memory_pmu.rt_l1d_response_without_classification_by_role[1].value == 0);
    assert(memory_pmu.scene_read_requests.value == 1);
    assert(memory_pmu.scene_unique_lines.size() == 1);
    assert(memory_pmu.memory_observer_request_mismatch.value == 0);
    assert(memory_pmu.memory_observer_response_mismatch.value == 0);
    assert(memory_pmu.l1d_classification_unmatched.value == 0);

    memory_pmu.cycles.value = 30;
    memory_pmu.observe_logical_memory_request(2, 0x2000, false, false);
    memory_pmu.observe_backend_memory_request(1, 0x2000, false, false);
    memory_pmu.observe_physical_l1d_request(true, 1, 0x2000 >> 7);
    memory_pmu.observe_actual_l1d_classification(1, true, false, true, false, false);
    memory_pmu.cycles.value = 35;
    memory_pmu.observe_backend_memory_response(1);
    assert(memory_pmu.rt_l1d_first_classification_by_role[2].value == 1);
    assert(memory_pmu.rt_l1d_first_classification_from_replay_by_role[2].value == 1);
    assert(memory_pmu.rt_l1d_read_hits_by_role[2].value == 0);
    assert(memory_pmu.rt_l1d_read_misses_by_role[2].value == 0);
    assert(memory_pmu.rt_l1d_response_without_classification_by_role[2].value == 0);

    memory_pmu.cycles.value = 36;
    memory_pmu.observe_logical_memory_request(1, 0x1000, false, false);
    assert(memory_pmu.scene_read_requests.value == 2);
    assert(memory_pmu.scene_repeated_line_requests.value == 1);
    assert(memory_pmu.scene_reuse_distance_histogram[0].value == 1);
    for (const auto& cache : memory_pmu.scene_shadow_caches) {
        assert(cache.rt_hits.value == 1);
        assert(cache.rt_misses.value == 1);
    }

    // A tag-only directory can use a live Node slot as a cross-target source.
    rt_pmu_scene_slot_directory_t retained(true);
    retained.reserve(0, 0, 1);
    retained.request(1, 1, 0, 0, 1, 0x4000, 0xf, false, false, false);
    assert(retained.misses.value == 1);
    retained.response(10, 1, 1, 0, 0xf, false);
    assert(retained.resident_locations() == 1);
    retained.reserve(1, 0, 2);
    retained.request(11, 1, 1, 0, 2, 0x4000, 0x3, false, false, false);
    assert(retained.resident_active_hits.value == 1);
    assert(retained.cross_target_resident_hits.value == 1);
    assert(retained.avoidable_memory_requests.value == 1);
    assert(retained.avoidable_memory_bytes.value == 64);
    assert(retained.requested_memory_bytes.value == 192);
    retained.tick(14, false);
    assert(retained.local_copy_completed.value == 1);
    assert(retained.local_copy_completed_bytes.value == 64);

    // Retained data survives unit issue until that physical slot is reserved.
    retained.issue(0, 1);
    retained.issue(1, 2);
    retained.reserve(1, 1, 3);
    retained.request(15, 1, 1, 1, 3, 0x4000, 0x3, false, false, false);
    assert(retained.resident_retained_hits.value == 1);
    retained.reserve(0, 0, 4);
    assert(retained.resident_overwrite_invalidations.value >= 1);

    // Active-only invalidates the same data as soon as the producer enters a Unit.
    rt_pmu_scene_slot_directory_t active_only(false);
    active_only.reserve(0, 0, 1);
    active_only.request(1, 1, 0, 0, 1, 0x5000, 0x3, false, false, false);
    active_only.response(2, 1, 1, 0, 0x3, false);
    active_only.issue(0, 1);
    active_only.reserve(1, 0, 2);
    active_only.request(3, 1, 1, 0, 2, 0x5000, 0x3, false, false, false);
    assert(active_only.resident_active_hits.value == 0);
    assert(active_only.resident_retained_hits.value == 0);
    assert(active_only.misses.value == 2);

    // A duplicate while the first miss is outstanding is a merge opportunity.
    rt_pmu_scene_slot_directory_t merging(true);
    merging.reserve(0, 0, 1);
    merging.request(1, 1, 0, 0, 1, 0x6000, 0xf, false, false, false);
    merging.reserve(1, 0, 2);
    merging.request(2, 1, 1, 0, 2, 0x6000, 0x3, false, false, false);
    assert(merging.inflight_merge_hits.value == 1);
    merging.response(5, 1, 1, 0, 0xf, false);
    assert(merging.local_copy_enqueued.value == 1);
    merging.tick(8, true);
    assert(merging.local_copy_response_conflict_cycles.value == 1);
    merging.tick(9, false);
    assert(merging.local_copy_completed.value == 1);
    assert(merging.local_copy_completed_bytes.value == 64);

    // A source invalidated before the modeled copy completes is not a feasible
    // memory saving unless the implementation pins or stalls that source.
    rt_pmu_scene_slot_directory_t canceled(false);
    canceled.reserve(0, 0, 1);
    canceled.request(1, 1, 0, 0, 1, 0x6800, 0xf, false, false, false);
    canceled.response(2, 1, 1, 0, 0xf, false);
    canceled.reserve(1, 0, 2);
    canceled.request(3, 1, 1, 0, 2, 0x6800, 0xf, false, false, false);
    canceled.issue(0, 1);
    canceled.tick(6, false);
    assert(canceled.local_copy_canceled.value == 1);
    assert(canceled.local_copy_canceled_bytes.value == 128);

    // Sector coverage is required: a lower-half record cannot satisfy a full line.
    rt_pmu_scene_slot_directory_t sectors(true);
    sectors.reserve(1, 0, 1);
    sectors.request(1, 1, 1, 0, 1, 0x7000, 0x3, false, false, false);
    sectors.response(2, 1, 1, 0, 0x3, false);
    sectors.reserve(0, 0, 2);
    sectors.request(3, 1, 0, 0, 2, 0x7000, 0xf, false, false, false);
    assert(sectors.partial_resident_matches.value == 1);
    assert(sectors.misses.value == 2);
    return 0;
}
