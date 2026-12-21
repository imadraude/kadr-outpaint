#!/usr/bin/env python3
"""Minimal glslc-compatible wrapper over glslangValidator for ggml-vulkan shader build."""
import os
import subprocess
import sys

def main() -> int:
    args = sys.argv[1:]
    if not args:
        print("glslc wrapper: no args", file=sys.stderr)
        return 1

    out_args = ["glslangValidator", "-V"]
    out_path = None
    in_path = None
    dep_file = None
    want_dep = False
    i = 0
    while i < len(args):
        a = args[i]
        if a == "-fshader-stage=compute":
            out_args += ["-S", "comp"]
        elif a.startswith("--target-env="):
            out_args += ["--target-env", a.split("=", 1)[1]]
        elif a == "-o" and i + 1 < len(args):
            i += 1
            out_path = args[i]
        elif a == "-MD":
            want_dep = True
        elif a == "-MF" and i + 1 < len(args):
            i += 1
            dep_file = args[i]
        elif a == "-O":
            # glslangValidator doesn't ship spirv-opt; compile cleanly with -Os omitted
            pass
        elif a == "-g":
            out_args.append("-g")
        elif a.startswith("-D") or a.startswith("-I"):
            out_args.append(a)
        elif a.startswith("-"):
            pass
        else:
            in_path = a
        i += 1

    if in_path is None:
        print("glslc wrapper: missing input file", file=sys.stderr)
        return 1

    in_dir = os.path.dirname(os.path.abspath(in_path))
    out_args += [
        "--preamble-text", "#extension GL_GOOGLE_include_directive : enable\n#extension GL_EXT_control_flow_attributes : enable\n",
        f"-I{in_dir}",
    ]

    write_stdout = (out_path == "-")
    if write_stdout:
        tmp_path = f"/data/data/com.termux/files/usr/tmp/glslc_{os.getpid()}.spv"
        out_args += ["-o", tmp_path, in_path]
    elif out_path:
        out_args += ["-o", out_path, in_path]
    else:
        out_args.append(in_path)

    res = subprocess.run(out_args, capture_output=True)
    if res.returncode != 0:
        if write_stdout and os.path.exists(tmp_path):
            os.remove(tmp_path)
        sys.stderr.buffer.write(res.stdout)
        sys.stderr.buffer.write(res.stderr)
        return res.returncode

    if write_stdout:
        with open(tmp_path, "rb") as f:
            sys.stdout.buffer.write(f.read())
        os.remove(tmp_path)

    if want_dep and dep_file and out_path and not write_stdout:
        try:
            with open(dep_file, "w") as df:
                df.write(f"{out_path}: {in_path}\n")
        except OSError:
            pass

    return 0

if __name__ == "__main__":
    raise SystemExit(main())
