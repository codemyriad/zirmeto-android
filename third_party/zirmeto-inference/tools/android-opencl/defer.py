"""Defer independent OpenCL programs in a disposable copy of the exact ggml pin.

The loader repeats a few patterns across hundreds of programs. Preserve the
original compiler arguments, kernel names, build order and release calls. Only
move a block if all of its effects after the first compile are accounted for.
In particular, keep hardware probes, tuning and buffer uploads at startup.
"""

import hashlib
import re
import sys
import textwrap
from collections import Counter
from pathlib import Path

PIN = "22d8e740d74e1f7b033a744a4b8d0440f11038f85cac559bc6b9a99fc37ae852"
EMBED_PIN = "6d251d56b50405e40f071fd68441ed6fa7c94ad3c46b810b2bc16ee1df4d392e"
LOADER = Path("ggml/src/ggml-opencl/ggml-opencl.cpp")
BLOCK = re.compile(r"^    (?:if [^;\n{}]+?)?\{\n(.*?)^    \}\s*?$", re.M | re.S)
EMBED = re.compile(
    r'^#ifdef GGML_OPENCL_EMBED_KERNELS\n'
    r'        const std::string kernel_src \{\n'
    r'            #include "([^"]+\.cl)\.h"\n'
    r'        \};\n#else\n'
    r'        const std::string kernel_src = read_file\("\1"\);\n'
    r'#endif\n', re.M
)
FIELDS = re.compile(r"^    cl_kernel ((?:kernel_\w+[, ]*)+)(?: = nullptr)?;", re.M)
BUILD = re.compile(
    r"^        (backend_ctx->(program_\w+)|(?:cl_program )?prog)\s*=\s*"
    r"build_program_from_source\(backend_ctx, (kernel_src|\(iq\w+_grid_src \+ kernel_src\))"
    r"\.c_str\(\),\s*([^;]+)\);", re.M
)
CREATE = re.compile(
    r"CL_CHECK\(\(backend_ctx->(kernel_\w+)\s*=\s*clCreateKernel\(\s*"
    r'(backend_ctx->program_\w+|prog)\s*,\s*"[\w]+"\s*,\s*&err\),\s*err\)\);'
)


def once(source, old, new):
    if source.count(old) != 1:
        raise ValueError(f"expected exactly one occurrence of {old!r}")
    return source.replace(old, new)


def deferred_body(source):
    # Progress dots are only meaningful in the startup progress log.
    return textwrap.indent(source.replace('        GGML_LOG_CONT(".");\n', ''), '    ')


def defer_gated(prefix, loader):
    """The gated delta network has its own table of 32 related kernels."""
    name = "kernel_gated_delta_net_f32"
    prefix = once(prefix, "cl_kernel " + name, "zi_opencl::Kernel " + name)
    start = loader.index("    // gated_delta_net: one kernel per")
    stop = loader.index("    // moe_combine", start)
    original = loader[start:stop]
    write = name + "[si][kda][tgpp][replay]"
    original = once(original, write, write + ".value")
    delayed = ("""    {
        auto pending = std::make_shared<zi_opencl::Program>([backend_ctx, compile_opts] {
            cl_int err;
""" + textwrap.indent(deferred_body(original), "    ") + """        });
        for (auto & size : backend_ctx->kernel_gated_delta_net_f32)
            for (auto & kda : size)
                for (auto & group : kda)
                    for (auto & slot : group) slot.bind(pending);
    }

""")
    return prefix, loader[:start] + delayed + loader[stop:]


def transform(source):
    start = source.index("static void load_cl_kernels(")
    stop = source.index("    backend_ctx->kernels_loaded = true;", start)
    prefix, loader, tail = source[:start], source[start:stop], source[stop:]
    programs = Counter(re.findall(r"\b(program_\w+)\b", source))
    accesses = Counter(re.findall(r"backend_ctx->(kernel_\w+)\b", loader))
    eligible = {field for fields in FIELDS.findall(prefix) for field in fields.split(", ")}
    # Avoid any slot that is released explicitly or accessed during setup.
    cleanup = prefix[prefix.index("~ggml_backend_opencl_context()"):]
    eligible.difference_update(re.findall(r"\bkernel_\w+", cleanup))
    slots = set()
    groups = 0

    def defer(match):
        nonlocal groups
        unchanged, body = match[0], match[1]
        creates = CREATE.findall(body)
        builds = list(BUILD.finditer(body))
        if not creates or not builds or body.count('#include "') != 1:
            return unchanged
        fields = [field for field, _ in creates]
        if any(field not in eligible or accesses[field] != 1 for field in fields):
            return unchanged
        first = builds[0]
        program = "backend_ctx->" + first[2] if first[2] else "prog"
        # Context programs are private to this block. Temporary programs may
        # be rebuilt with different flags, with each result released in turn.
        if first[2] and (programs[first[2]] != 2 + len(fields) or len(builds) != 1):
            return unchanged
        if not first[2] and first[1] != "cl_program prog":
            return unchanged
        if any(handle != program for _, handle in creates):
            return unchanged
        if any("*" in b[4] or "false" in b[4] or b[3] != first[3] for b in builds):
            return unchanged
        setup, work = body[:first.start()], body[first.start():]
        remaining = CREATE.sub("", BUILD.sub("", work))
        remaining = remaining.replace("CL_CHECK(clReleaseProgram(prog));", "").replace('GGML_LOG_CONT(".");', "")
        if re.sub(r"//[^\n]*", "", remaining).strip() or setup.count("{") != setup.count("}"):
            return unchanged
        # Leave compiler options and device checks at startup. Move just the
        # self-contained source declaration so unused programs stay compressed.
        declaration = EMBED.search(setup)
        if not declaration:
            return unchanged
        setup = setup[:declaration.start()] + setup[declaration.end():]
        if "kernel_src" in setup:
            return unchanged
        if slots.intersection(fields):
            raise ValueError("two initializers for one kernel")
        slots.update(fields)
        groups += 1
        # The loader's other locals are gone at first use. Own the flags
        # and, for quantized operations, a copy of the input codebook.
        grid = re.match(r"\((iq\w+_grid_src)", first[3])
        capture = f"{grid[1]}, " if grid else ""
        flags = ", ".join(f"flags{i} = std::string({b[4]})" for i, b in enumerate(builds))
        indices = iter(range(len(builds)))
        work = CREATE.sub(lambda m: m[0].replace("->" + m[1], "->" + m[1] + ".value"), work)
        work = BUILD.sub(
            lambda m: f"        {m[1]} = build_program_from_source(backend_ctx, source.c_str(), flags{next(indices)});",
            work,
        )
        delayed = (
            "        auto pending = std::make_shared<zi_opencl::Program>("
            f"[backend_ctx, {capture}{flags}] {{\n"
            f"{deferred_body(declaration[0])}"
            f"            const auto & source = {first[3]};\n"
            f"            cl_int err;\n{deferred_body(work)}        }});\n"
        )
        delayed += "".join(f"        backend_ctx->{field}.bind(pending);\n" for field in fields)
        return unchanged.replace(body, setup + delayed)

    def declarations(match):
        fields = match[1].split(", ")
        if not slots.intersection(fields):
            return match[0]
        if " = nullptr;" in match[0] and len(fields) != 1:
            raise ValueError("unexpected multi-field initializer")
        return "\n".join(
            "    " + ("zi_opencl::Kernel" if k in slots else "cl_kernel") + f" {k};" for k in fields
        )

    loader = BLOCK.sub(defer, loader)
    if (groups, len(slots)) != (204, 349):
        raise ValueError(f"unexpected OpenCL layout ({groups} groups, {len(slots)} kernels)")
    prefix = FIELDS.sub(declarations, prefix)
    prefix, loader = defer_gated(prefix, loader)
    include = "#include <CL/cl.h>"
    helper = Path(__file__).with_name("deferred.h").read_text()
    return once(prefix, include, include + "\n" + helper) + loader + tail


def prepare(root):
    path = root / LOADER
    source = path.read_bytes()
    if hashlib.sha256(source).hexdigest() != PIN:
        raise ValueError("Expected the unmodified OpenCL source at the pinned revision")
    generator = path.parent / "kernels/embed_kernel.py"
    if hashlib.sha256(generator.read_bytes()).hexdigest() != EMBED_PIN:
        raise ValueError("Expected the unmodified OpenCL kernel generator")
    loader = transform(source.decode("utf-8")).encode("utf-8")
    embed = Path(__file__).with_name("embed.py").read_bytes()
    path.write_bytes(loader)
    generator.write_bytes(embed)


if __name__ == "__main__":
    prepare(Path(sys.argv[1]))
