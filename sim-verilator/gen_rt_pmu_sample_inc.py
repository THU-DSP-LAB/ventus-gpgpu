#!/usr/bin/env python3
"""Bind simulation-only RT PMU sampling to the emitted Verilator hierarchy."""

import json
import re
import sys
from pathlib import Path


CORE = "__PVT__pipe__DOT__rtSubsystem__DOT__core__DOT__"
PUBLIC_CORE = "pipe__DOT__rtSubsystem__DOT__core__DOT__"
PUBLIC_SUBSYSTEM = "pipe__DOT__rtSubsystem__DOT__"
PUBLIC_DCACHE_ADAPTER = "pipe__DOT__rtMemory__DOT__globalAdapter__DOT__"
PUBLIC_CORE_REQ_PIPE = "dcache__DOT__coreReqPipe__DOT__"
SM = "__PVT__GPGPU_SimTop__DOT__gpgpu__DOT__GPU__DOT__sm_wrapper_inst_"


def unit_count(verilog: str, module: str, unit: str, prefix: str) -> int:
    match = re.search(rf"(?ms)^module {module}\(.*?^endmodule", verilog)
    if not match:
        raise ValueError(f"{module} is absent from emitted RTL")
    indices = sorted({int(i) for i in re.findall(rf"\b{unit} {prefix}_(\d+)\s*\(", match.group())})
    if not indices or indices != list(range(len(indices))):
        raise ValueError(f"{unit} instances are absent or noncontiguous: {indices}")
    return len(indices)


def emit_sm_pre(sm_index: int, nodes: int, primitives: int, instances: int,
                requester_source_bit: int, set_index_bits: int) -> list[str]:
    lines = [
        "    {",
        f"        auto* sm = dut->rootp->{SM}{sm_index};",
        f"        auto& pmu = rt_pmu[{sm_index}];",
        "        pmu.cycles.add();",
        f"        const auto& scene = sm->{CORE}_operandFetch_io_nodeOperand_bits_globalData;",
        "        const unsigned children = rt_pmu_node_children(scene.data());",
        f"        const bool node_ready = sm->{CORE}_compute_io_nodeOperand_ready;",
        f"        const bool node_valid = sm->{CORE}_compute_io_nodeOperand_valid_T;",
        f"        const bool node_pending = sm->{CORE}_operandFetch_io_nodeOperand_valid;",
        "        pmu.node_accept[children].handshake(node_valid, node_ready);",
        "        pmu.node_credit_wait_cycles[children].stall(node_pending, node_ready);",
        "        bool all_nodes_busy = true;",
        "        bool node_owner_selected = false;",
    ]
    for i in range(nodes):
        base = f"sm->{CORE}compute__DOT__nodes_{i}__DOT__"
        lines += [
            f"        pmu.pre_node_state[{i}] = {base}state;",
            f"        if (node_valid && node_ready && {base}state == 0 && !node_owner_selected) {{",
            f"            pmu.node_owner_children[{i}] = children;",
            "            node_owner_selected = true;",
            "        }",
            f"        pmu.pre_node_children[{i}] = pmu.node_owner_children[{i}];",
            f"        all_nodes_busy &= {base}state != 0;",
            f"        if ({base}state != 0 && {base}state != 5) pmu.node_compute_cycles[pmu.node_owner_children[{i}]].add();",
        ]
    lines += [
        "        pmu.node_wait_all_busy.sample(node_pending && all_nodes_busy);",
        f"        const bool primitive_ready = sm->{CORE}_compute_io_primitiveOperand_ready;",
        f"        const bool primitive_pending = sm->{CORE}_operandFetch_io_primitiveOperand_valid;",
        f"        const unsigned pending_kind = rt_pmu_primitive_kind(sm->{CORE}_operandFetch_io_primitiveOperand_bits_selectedFrontierEntry);",
        "        pmu.primitive_credit_wait_cycles[pending_kind].stall(primitive_pending, primitive_ready);",
        "        bool all_primitive_procedural = true;",
    ]
    for i in range(primitives):
        p = f"sm->{CORE}compute__DOT__primitives_{i}"
        input_valid = f"sm->{PUBLIC_CORE}compute__DOT____Vcellinp__primitives_{i}__io_in_valid"
        lines += [
            "        {",
            f"            auto* unit = {p};",
            "            const unsigned held_kind = rt_pmu_primitive_kind(unit->__PVT__heldOperand_selectedFrontierEntry);",
            f"            pmu.pre_primitive_state[{i}] = unit->__PVT__state;",
            f"            pmu.pre_primitive_kind[{i}] = held_kind;",
            f"            pmu.primitive_accept[pending_kind].handshake({input_valid}, unit->__PVT__io_in_ready);",
            "            pmu.primitive_compute_cycles[held_kind].sample(unit->__PVT__state != 0 && unit->__PVT__state != 8);",
            "            all_primitive_procedural &= unit->__PVT__state != 0 && held_kind == 1;",
            "        }",
        ]
    lines += [
        "        pmu.triangle_wait_all_procedural.sample(primitive_pending && !primitive_ready && pending_kind == 0 && all_primitive_procedural);",
    ]
    if instances != 1:
        raise ValueError("RT PMU sampling currently requires one Instance Unit per SM")
    base = f"sm->{CORE}compute__DOT__instances_0__DOT__"
    lines += [
        f"        pmu.pre_instance_state = {base}state;",
        f"        pmu.instance_accept.sample(sm->{CORE}_compute_io_instanceOperand_valid_T && {base}state == 0);",
        f"        pmu.instance_credit_wait_cycles.sample(sm->{CORE}_operandFetch_io_instanceOperand_valid && {base}state != 0);",
        f"        pmu.instance_compute_cycles.sample({base}state != 0 && {base}state != 6);",
    ]
    fetch = f"sm->{PUBLIC_CORE}operandFetch__DOT__"
    core = f"sm->{PUBLIC_CORE}"
    subsystem = f"sm->{PUBLIC_SUBSYSTEM}"
    dcache_adapter = f"sm->{PUBLIC_DCACHE_ADAPTER}"
    core_req_pipe = f"sm->{PUBLIC_CORE_REQ_PIPE}"
    commit = f"sm->{PUBLIC_CORE}commit__DOT__"
    publisher = f"sm->{PUBLIC_CORE}publisher__DOT__"
    lines += [
        f"        const bool fetch_req_valid = {fetch}io_memoryRequest_valid;",
        f"        const bool fetch_req_ready = {fetch}io_memoryRequest_ready;",
        f"        const unsigned fetch_req_role = rt_pmu_memory_role({fetch}io_memoryRequest_bits_operandRole);",
        f"        const bool fetch_rsp_valid = {fetch}io_memoryResponse_valid;",
        f"        const bool fetch_rsp_ready = {fetch}io_memoryResponse_ready;",
        f"        const unsigned fetch_rsp_role = rt_pmu_memory_role({fetch}io_memoryResponse_bits_operandRole);",
        "        const bool fetch_rsp_fire = fetch_rsp_valid && fetch_rsp_ready;",
        "        pmu.tick_scene_slot_directories(fetch_rsp_fire);",
        f"        if ({fetch}io_nodeReservation_valid) pmu.observe_scene_slot_reservation(0, {fetch}io_nodeReservation_bits_slotIndex, {fetch}io_nodeReservation_bits_ownerRequestIndex);",
        f"        if ({fetch}io_primitiveReservation_valid) pmu.observe_scene_slot_reservation(1, {fetch}io_primitiveReservation_bits_slotIndex, {fetch}io_primitiveReservation_bits_ownerRequestIndex);",
        f"        if ({fetch}io_instanceReservation_valid) pmu.observe_scene_slot_reservation(2, {fetch}io_instanceReservation_bits_slotIndex, {fetch}io_instanceReservation_bits_ownerRequestIndex);",
        "        pmu.sample_response_wait();",
        "        pmu.fetch_request_accept[fetch_req_role].handshake(fetch_req_valid, fetch_req_ready);",
        "        pmu.fetch_request_stall_cycles[fetch_req_role].stall(fetch_req_valid, fetch_req_ready);",
        "        pmu.fetch_response_accept[fetch_rsp_role].handshake(fetch_rsp_valid, fetch_rsp_ready);",
        "        pmu.fetch_response_stall_cycles[fetch_rsp_role].stall(fetch_rsp_valid, fetch_rsp_ready);",
        "        if (fetch_req_valid && fetch_req_ready) pmu.fetch_request(fetch_req_role);",
        "        if (fetch_rsp_valid && fetch_rsp_ready) pmu.fetch_response(fetch_rsp_role);",
        f"        if (fetch_req_valid && fetch_req_ready && (fetch_req_role == 1 || fetch_req_role == 2)) pmu.observe_scene_slot_request(fetch_req_role, {fetch}packet_target, {fetch}io_memoryRequest_bits_destinationIndex, {fetch}io_memoryRequest_bits_ownerRequestIndex, {fetch}io_memoryRequest_bits_blockAddress, {fetch}io_memoryRequest_bits_fragmentValid, {fetch}packet_isStagedRecord, {fetch}packet_isRecordTail, {fetch}packet_isAuxiliary);",
        f"        if (fetch_rsp_fire && (fetch_rsp_role == 1 || fetch_rsp_role == 2)) pmu.observe_scene_slot_response(fetch_rsp_role, {fetch}io_memoryResponse_bits_ownerRequestIndex, {fetch}io_memoryResponse_bits_destinationIndex, {fetch}io_memoryResponse_bits_fragmentValid, {fetch}io_memoryResponse_bits_accessFault);",
        f"        if ({fetch}io_nodeOperand_valid && {fetch}io_nodeOperand_ready) pmu.observe_scene_slot_issue(0, {fetch}io_nodeOperand_bits_requestControlIndex);",
        f"        if ({fetch}io_primitiveOperand_valid && {fetch}io_primitiveOperand_ready) pmu.observe_scene_slot_issue(1, {fetch}io_primitiveOperand_bits_requestControlIndex);",
        f"        if ({fetch}io_instanceOperand_valid && {fetch}io_instanceOperand_ready) pmu.observe_scene_slot_issue(2, {fetch}io_instanceOperand_bits_requestControlIndex);",
        f"        const bool memory_req_valid = {core}io_memoryRequest_valid;",
        f"        const bool memory_req_ready = {core}io_memoryRequest_ready;",
        f"        const unsigned memory_req_role = rt_pmu_memory_role({core}io_memoryRequest_bits_operandRole);",
        "        pmu.memory_request_accept[memory_req_role].handshake(memory_req_valid, memory_req_ready);",
        "        pmu.memory_request_stall_cycles[memory_req_role].stall(memory_req_valid, memory_req_ready);",
        f"        if (memory_req_valid && memory_req_ready) pmu.observe_logical_memory_request(memory_req_role, {core}io_memoryRequest_bits_blockAddress, {core}io_memoryRequest_bits_accessKind == 0, {core}io_memoryRequest_bits_isWrite);",
        f"        const bool backend_req_fire = {subsystem}io_memoryRequest_valid && {subsystem}io_memoryRequest_ready;",
        f"        if (backend_req_fire) pmu.observe_backend_memory_request({subsystem}io_memoryRequest_bits_localTransactionId, {subsystem}io_memoryRequest_bits_blockAddress, {subsystem}io_memoryRequest_bits_accessKind == 0, {subsystem}io_memoryRequest_bits_isWrite);",
        f"        const bool physical_l1d_fire = {dcache_adapter}io_memoryRequest_valid && {dcache_adapter}io_memoryRequest_ready;",
        f"        if (physical_l1d_fire) {{",
        f"            const bool requester_is_rt = (({dcache_adapter}io_memoryRequest_bits_instrId >> {requester_source_bit}) & 1U) != 0;",
        f"            const uint64_t line_address = (uint64_t({dcache_adapter}io_memoryRequest_bits_tag) << {set_index_bits}) | {dcache_adapter}io_memoryRequest_bits_setIdx;",
        f"            const unsigned requester_local_id = {dcache_adapter}io_memoryRequest_bits_instrId & ((1U << {requester_source_bit}) - 1U);",
        "            pmu.observe_physical_l1d_request(requester_is_rt, requester_local_id, line_address);",
        "        }",
        f"        const bool actual_l1d_classification = {core_req_pipe}io_perfReqFire;",
        f"        const unsigned actual_l1d_id = {core_req_pipe}_Queue1_CoreReqPipe_st1_io_deq_bits_Req_instrId;",
        f"        if (actual_l1d_classification && ((actual_l1d_id >> {requester_source_bit}) & 1U)) pmu.observe_actual_l1d_classification(actual_l1d_id & ((1U << {requester_source_bit}) - 1U), {core_req_pipe}io_perfReqFromReplay, {core_req_pipe}io_perfIsUncached, {core_req_pipe}io_perfIsRead, {core_req_pipe}io_perfIsWrite, {core_req_pipe}io_perfIsHit);",
        f"        const bool backend_rsp_fire = {subsystem}io_memoryResponse_valid && {subsystem}io_memoryResponse_ready;",
        f"        if (backend_rsp_fire) pmu.observe_backend_memory_response({subsystem}io_memoryResponse_bits_localTransactionId);",
    ]
    for i in range(8):
        lines += [
            f"        pmu.commit_offer_accept[{i}].handshake({commit}io_offer_{i}_valid, {commit}io_offer_{i}_ready);",
            f"        pmu.commit_offer_stall_cycles[{i}].stall({commit}io_offer_{i}_valid, {commit}io_offer_{i}_ready);",
        ]
    lines += [
        f"        pmu.commit_control_write_accept.handshake({commit}io_controlWrite_valid, {commit}io_controlWrite_ready);",
        f"        pmu.commit_completion_accept.handshake({commit}io_completion_valid, {commit}io_completion_ready);",
    ]
    for channel, name in (
        ("privatePublication", "private_publication"),
        ("boundaryPublication", "boundary_publication"),
        ("memoryRequest", "publication_memory_request"),
        ("memoryResponse", "publication_memory_response"),
        ("privateAck", "private_ack"),
        ("boundaryAck", "boundary_ack"),
    ):
        lines += [
            f"        pmu.{name}_accept.handshake({publisher}io_{channel}_valid, {publisher}io_{channel}_ready);",
            f"        pmu.{name}_stall_cycles.stall({publisher}io_{channel}_valid, {publisher}io_{channel}_ready);",
        ]
    lines += [
        f"        if ({publisher}io_memoryRequest_valid && {publisher}io_memoryRequest_ready) {{",
        "            pmu.publication_request();",
        "        }",
        f"        if ({publisher}io_memoryResponse_valid && {publisher}io_memoryResponse_ready) {{",
        "            pmu.publication_response();",
        "        }",
        "    }",
    ]
    return lines


def emit_sm_post(sm_index: int, nodes: int, primitives: int) -> list[str]:
    lines = [
        "    {",
        f"        auto* sm = dut->rootp->{SM}{sm_index};",
        f"        auto& pmu = rt_pmu[{sm_index}];",
    ]
    for i in range(nodes):
        state = f"sm->{CORE}compute__DOT__nodes_{i}__DOT__state"
        lines += [
            f"        pmu.node_result[pmu.pre_node_children[{i}]].output_exit(pmu.pre_node_state[{i}], {state}, 5);",
            f"        pmu.node_output_held_cycles[pmu.pre_node_children[{i}]].output_held(pmu.pre_node_state[{i}], {state}, 5);",
        ]
    for i in range(primitives):
        state = f"sm->{CORE}compute__DOT__primitives_{i}->__PVT__state"
        lines += [
            f"        pmu.primitive_result[pmu.pre_primitive_kind[{i}]].output_exit(pmu.pre_primitive_state[{i}], {state}, 8);",
            f"        pmu.primitive_output_held_cycles[pmu.pre_primitive_kind[{i}]].output_held(pmu.pre_primitive_state[{i}], {state}, 8);",
        ]
    state = f"sm->{CORE}compute__DOT__instances_0__DOT__state"
    lines += [
        f"        pmu.instance_result.output_exit(pmu.pre_instance_state, {state}, 6);",
        f"        pmu.instance_output_held_cycles.output_held(pmu.pre_instance_state, {state}, 6);",
        "    }",
    ]
    return lines


def main() -> int:
    if len(sys.argv) != 4:
        print("usage: gen_rt_pmu_sample_inc.py parameters.json dut.v output.inc", file=sys.stderr)
        return 2
    params = json.loads(Path(sys.argv[1]).read_text(encoding="utf-8"))
    rtl = Path(sys.argv[2]).read_text(encoding="utf-8")
    num_sm = params["num_sm"]
    if not isinstance(num_sm, int) or num_sm < 1:
        raise ValueError("num_sm must be a positive integer")
    nodes = unit_count(rtl, "RtComputeCluster", "RtNodeUnit", "nodes")
    primitives = unit_count(rtl, "RtComputeCluster", "RtPrimitiveUnit", "primitives")
    instances = unit_count(rtl, "RtComputeCluster", "RtInstanceUnit", "instances")
    requester_tag_bits = params["memory_requester_tag_bits"]
    requester_source_bit = requester_tag_bits - 1
    set_index_bits = params["dcache_SetIdxBits"]
    outstanding_entries = params["rt_outstanding_entries"]
    lines = [
        "// Generated by gen_rt_pmu_sample_inc.py; do not edit by hand.",
        f"static constexpr unsigned GENERATED_RT_PMU_NODE_UNITS = {nodes};",
        f"static constexpr unsigned GENERATED_RT_PMU_PRIMITIVE_UNITS = {primitives};",
        f"static constexpr unsigned GENERATED_RT_PMU_OUTSTANDING_ENTRIES = {outstanding_entries};",
        "void ventus_rtlsim_t::sample_rt_pmu_preedge() {",
        "    if (dut->reset) return;",
        "    if (!rt_pmu_has_window) { rt_pmu_has_window = true; rt_pmu_begin_time = contextp->time(); }",
        "    rt_pmu_end_time = contextp->time();",
    ]
    for sm in range(num_sm):
        lines.extend(emit_sm_pre(sm, nodes, primitives, instances,
                                 requester_source_bit, set_index_bits))
    lines += ["}", "", "void ventus_rtlsim_t::sample_rt_pmu_postedge() {", "    if (dut->reset) return;"]
    for sm in range(num_sm):
        lines.extend(emit_sm_post(sm, nodes, primitives))
    lines += ["}", ""]
    Path(sys.argv[3]).write_text("\n".join(lines), encoding="utf-8")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
