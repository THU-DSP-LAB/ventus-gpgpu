// Standalone generated-RTL numeric gate. Compare every result to the unchanged
// Spike integer model AND correctly rounded host FP32 reciprocal (RT saturation).
// Four full mantissa domains, both signs: normals at exponent 127, every nonzero
// subnormal, and the two input exponents producing subnormal reciprocal outputs.
#include "VRtFp32Reciprocal.h"
#include "verilated.h"
#define VENTUS_RT_STANDALONE
#include "ventus_rt.h"
#include <cstdint>
#include <cstdio>
#include <cstring>

static uint32_t exact_bits(uint32_t input) {
  float x, reciprocal;
  std::memcpy(&x, &input, sizeof(x));
  reciprocal = 1.0f / x;
  uint32_t result;
  std::memcpy(&result, &reciprocal, sizeof(result));
  if ((result & 0x7fffffffu) == 0x7f800000u)
    result = (result & 0x80000000u) | 0x7f7fffffu;
  return result;
}

int main(int argc, char **argv) {
  Verilated::commandArgs(argc, argv);
  VRtFp32Reciprocal dut;
  dut.clock = 0; dut.reset = 1;
  dut.io_in_valid = 0; dut.io_out_ready = 1;
  for (int i = 0; i < 2; ++i) {
    dut.eval(); dut.clock = 1; dut.eval(); dut.clock = 0;
  }
  dut.reset = 0;
  uint64_t total = 0;
  for (const uint32_t sign : {0u, 0x80000000u}) {
    for (const uint32_t exponent : {127u, 0u, 253u, 254u}) {
      const uint32_t first = exponent == 0 ? 1u : 0u;
      const uint32_t count = (1u << 23) - first;
      uint32_t issued = 0, received = 0, max_ulp = 0;
      uint64_t exact = 0, cycles = 0;
      while (received < count && cycles < uint64_t(count) + 32) {
        dut.clock = 0;
        dut.io_in_valid = issued < count;
        dut.io_in_bits = sign | (exponent << 23) | (first + issued);
        dut.eval();
        const bool in_fire = dut.io_in_valid && dut.io_in_ready;
        if (dut.io_out_valid) {
          if (received >= issued) {
            std::fprintf(stderr, "Unsolicited output at cycle %llu\n", (unsigned long long)cycles);
            return 1;
          }
          const uint32_t input = sign | (exponent << 23) | (first + received);
          const uint32_t actual = dut.io_out_bits;
          const uint32_t model = ventus_rt::vtas_v2_rtcore_reciprocal_bits(input);
          const uint32_t rounded = exact_bits(input);
          const uint32_t ulp = actual > rounded ? actual - rounded : rounded - actual;
          if (actual != model || ulp > 1) {
            std::fprintf(stderr, "FAIL input=%08x rtl=%08x model=%08x rounded=%08x ulp=%u\n",
                         input, actual, model, rounded, ulp);
            return 1;
          }
          if (!ulp) ++exact;
          if (ulp > max_ulp) max_ulp = ulp;
          ++received;
        }
        dut.clock = 1; dut.eval();
        if (in_fire) ++issued;
        ++cycles;
      }
      if (issued != count || received != count || cycles != uint64_t(count) + 7) {
        std::fprintf(stderr, "FAIL throughput issued=%u received=%u count=%u cycles=%llu\n",
                     issued, received, count, (unsigned long long)cycles);
        return 1;
      }
      total += received;
      std::printf("PASS sign=%u exponent=%u count=%u max_ulp=%u exact=%llu cycles=%llu\n",
                  sign >> 31, exponent, count, max_ulp, (unsigned long long)exact,
                  (unsigned long long)cycles);
      std::fflush(stdout);
    }
  }
  dut.clock = 0; dut.io_in_valid = 0; dut.eval();
  if (dut.io_out_valid) return 1;
  dut.final();
  std::printf("PASS total=%llu; all RTL bits equal unchanged Spike model\n", (unsigned long long)total);
}
