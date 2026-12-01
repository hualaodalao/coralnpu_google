load("//rules:coco_tb.bzl", "verilator_cocotb_model")
load("//rules:coralflow_test.bzl", "coralflow_test")
load("//rules:coralnpu_v2.bzl", "coralnpu_v2_binary")
load(
    "//tests/cocotb:build_defs.bzl",
    "VERILATOR_BUILD_ARGS",
)

package(default_visibility = ["//visibility:public"])

coralnpu_v2_binary(
    name = "hive_smoke_test",
    hdrs = ["hive_isa.h"],
    srcs = ["hive_smoke_test.cc"],
)

coralnpu_v2_binary(
    name = "hive_qwr4_test",
    hdrs = ["hive_isa.h"],
    srcs = ["hive_qwr4_test.cc"],
)

# HiveCoreMiniAxi is not in coralflow_test's _TOPLEVEL_MODELS, so tests pass
# this model explicitly.
verilator_cocotb_model(
    name = "hive_core_mini_axi_model",
    cflags = VERILATOR_BUILD_ARGS,
    hdl_toplevel = "HiveCoreMiniAxi",
    trace = False,
    verilog_source = "//hdl/chisel/src/coralnpu:HiveCoreMiniAxi.sv",
    vlt_tpl = "//coralnpu_test_utils:dispatch.vlt.tpl",
    deps = [
        "//hdl/verilog:sram_backdoor",
    ],
)

coralflow_test(
    name = "hive_smoke_cocotb_test",
    size = "medium",
    srcs = ["hive_smoke_test.py"],
    data = [":hive_smoke_test.elf"],
    elf = ":hive_smoke_test.elf",
    targets = ["verilator"],
    verilator_model = ":hive_core_mini_axi_model",
    deps = [
        "@bazel_tools//tools/python/runfiles",
    ],
)

coralflow_test(
    name = "hive_qwr4_cocotb_test",
    size = "medium",
    srcs = [
        "hive_qwr4_test.py",
        "hive_smoke_test.py",
    ],
    data = [":hive_qwr4_test.elf"],
    elf = ":hive_qwr4_test.elf",
    targets = ["verilator"],
    verilator_model = ":hive_core_mini_axi_model",
    deps = [
        "@bazel_tools//tools/python/runfiles",
    ],
)
