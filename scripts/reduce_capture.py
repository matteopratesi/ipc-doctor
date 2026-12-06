#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reduce a raw pidin capture to the processes that the tests need.

Copies the header line and whole process blocks, byte for byte, from
threads.txt, threads-v.txt, channels.txt and fds.txt. threads.txt is
required, a missing other file is skipped. All files are checked before
anything is written. out_dir is then replaced as a whole: only its
EXPECTED.md is carried over.

Kept processes: those named with --keep (default: procnto-smp-instr, pidin
and the demo programs), plus, according to threads.txt, the processes that
a demo thread waits on and those that wait on a demo process.
"""

import argparse
import os
import re
import shutil
import signal
import stat
import sys
import tempfile
from pathlib import Path

DEMOS = ("audio-srv", "config-srv", "demo-client", "mutex-demo")
DEFAULT_KEEP = ("procnto-smp-instr", "pidin") + DEMOS
FILES = ("threads.txt", "threads-v.txt", "channels.txt", "fds.txt")
CARRIED_OVER = ("EXPECTED.md",)

THREADS_TITLES = b"     pid tid name               thread name          STATE          Blocked"
# Blocked 28 characters wide, the default of pidin, or 60, as capture.sh asks
# for threads-v.txt.
THREADS_HEADER = THREADS_TITLES.ljust(96) + b"\n"
WIDE_THREADS_HEADER = THREADS_TITLES.ljust(128) + b"\n"
PID_TID = re.compile(rb" *\d+ +\d+ ")
# File: accepted headers, start of a process line up to the name column, and
# whether lines starting with a tab follow a process line.
FORMATS = {
    "threads.txt": ((THREADS_HEADER,), PID_TID, False),
    "threads-v.txt": ((THREADS_HEADER, WIDE_THREADS_HEADER), PID_TID, False),
    "channels.txt": ((b"     pid tid name".ljust(82) + b"\n",), PID_TID, True),
    "fds.txt": ((b"     pid name".ljust(38) + b"\n",), re.compile(rb" *\d+ "), True),
}

NOT_TEXT = re.compile(rb"[^\t\n\x20-\x7e]")
PID = re.compile(rb" *(\d+)")
FIRST_INT = re.compile(rb"\d+")
MUTEX_OWNER = re.compile(rb"\) (\d+)-\d+")


class Capture:
    """One pidin output file, checked: header line and process blocks."""

    def __init__(self, path):
        headers, start_re, detail_lines = FORMATS[path.name]
        data = path.read_bytes()
        bad = NOT_TEXT.search(data)
        if bad:
            raise ValueError(f"{path}: byte {bad.group()!r} at offset {bad.start()}: "
                             "not printable ASCII")
        if not data.endswith(b"\n"):
            raise ValueError(f"{path}: empty, or the last line has no newline")
        lines = [line + b"\n" for line in data[:-1].split(b"\n")]
        if lines[0] not in headers:
            raise ValueError(f"{path}:1: unexpected header {lines[0]!r}")

        header = self.header = lines[0]
        self.name_col = header.index(b"name")
        thread_name_col = header.find(b"thread name")
        self.name_end = thread_name_col if thread_name_col > 0 else None
        blocked_col = header.find(b"Blocked")
        self.blocks = []  # [pid, [lines]]
        seen = set()
        for lineno, line in enumerate(lines[1:], start=2):
            where = f"{path}:{lineno}"
            if line.startswith(b"\t") and detail_lines and self.blocks:
                self.blocks[-1][1].append(line)
                continue
            if not start_re.fullmatch(line, 0, self.name_col):
                raise ValueError(f"{where}: not a process line: {line!r}")
            if blocked_col > 0 and (b"\t" in line or len(line) - 1 < blocked_col):
                raise ValueError(f"{where}: tab or line ending before Blocked: {line!r}")
            pid = int(PID.match(line).group(1))
            if self.blocks and self.blocks[-1][0] == pid:
                self.blocks[-1][1].append(line)
            elif pid in seen:
                raise ValueError(f"{where}: pid {pid} appears in two blocks")
            else:
                seen.add(pid)
                self.blocks.append([pid, [line]])
        if not self.blocks:
            raise ValueError(f"{path}: no process")

    def name(self, block):
        """Process name without directories."""
        field = block[1][0][self.name_col:self.name_end].strip()
        return field.rsplit(b"/", 1)[-1].decode("ascii")

    def demo_pids(self):
        return {b[0] for b in self.blocks if self.name(b) in DEMOS}


def wait_targets(threads):
    """(pid, target pid) for each REPLY, SEND or MUTEX thread in threads.txt."""
    state_col = threads.header.index(b"STATE")
    blocked_col = threads.header.index(b"Blocked")
    for pid, lines in threads.blocks:
        for line in lines:
            state = line[state_col:blocked_col].strip()
            blocked = line[blocked_col:].strip()
            if state in (b"REPLY", b"SEND"):
                m = FIRST_INT.match(blocked)
            elif state == b"MUTEX":
                m = MUTEX_OWNER.search(blocked)
            else:
                continue
            if m:
                yield pid, int(m.group(1) if m.lastindex else m.group(0))


def check_fds_rc(raw_dir):
    """Older captures saved the exit status of pidin fds in fds.rc."""
    path = raw_dir / "fds.rc"
    if path.exists() and path.read_bytes().strip() != b"0":
        raise ValueError(f"{path}: pidin fds did not exit with 0: fds.txt may be cut")


def carried_over(out_dir):
    """Names of the files in out_dir to keep. Fails on any unknown entry."""
    if not os.path.lexists(out_dir):
        return []
    if out_dir.is_symlink() or not out_dir.is_dir():
        raise ValueError(f"{out_dir}: not a directory")
    names = []
    for entry in sorted(out_dir.iterdir()):
        if entry.name not in FILES + CARRIED_OVER or not stat.S_ISREG(entry.lstat().st_mode):
            raise ValueError(f"{entry}: unexpected entry in out_dir, remove it first")
        if entry.name in CARRIED_OVER:
            names.append(entry.name)
    return names


def replace_dir(out_dir, outputs, keep_files):
    """Writes outputs to a new directory, then puts it in place of out_dir."""
    out_dir.parent.mkdir(parents=True, exist_ok=True)
    work = Path(tempfile.mkdtemp(prefix=f".{out_dir.name}.", dir=out_dir.parent))
    new, old = work / "new", work / "old"
    try:
        new.mkdir()
        for name, data in outputs.items():
            (new / name).write_bytes(data)
        for name in keep_files:
            shutil.copy2(out_dir / name, new / name)
        if os.path.lexists(out_dir):
            os.rename(out_dir, old)
        os.rename(new, out_dir)
    finally:
        if os.path.lexists(old) and not os.path.lexists(out_dir):
            os.rename(old, out_dir)
        shutil.rmtree(work)


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--keep", action="append", metavar="NAME",
                        help="process name to keep; repeatable")
    parser.add_argument("raw_dir", type=Path)
    parser.add_argument("out_dir", type=Path)
    args = parser.parse_args()

    if args.raw_dir.resolve() == args.out_dir.resolve():
        parser.error("raw_dir and out_dir must differ")
    if not (args.raw_dir / "threads.txt").is_file():
        parser.error(f"{args.raw_dir / 'threads.txt'} not found")
    keep = set(args.keep or DEFAULT_KEEP)

    keep_files = carried_over(args.out_dir)
    check_fds_rc(args.raw_dir)
    caps = {name: Capture(args.raw_dir / name)
            for name in FILES if (args.raw_dir / name).is_file()}
    threads = caps["threads.txt"]
    demo_pids = threads.demo_pids()
    for name, cap in caps.items():
        if cap.demo_pids() != demo_pids:
            raise ValueError(f"demo pids differ: threads.txt {sorted(demo_pids)}, "
                             f"{name} {sorted(cap.demo_pids())}")
    connected = set()
    for pid, target in wait_targets(threads):
        if pid in demo_pids:
            connected.add(target)
        if target in demo_pids:
            connected.add(pid)

    outputs = {}
    for name, cap in caps.items():
        kept = [b for b in cap.blocks if cap.name(b) in keep or b[0] in connected]
        if not kept:
            raise ValueError(f"{args.raw_dir / name}: no process to keep")
        outputs[name] = cap.header + b"".join(line for b in kept for line in b[1])
        names = sorted({cap.name(b) for b in kept})
        print(f"{name}: kept {len(kept)} of {len(cap.blocks)} blocks: {' '.join(names)}",
              file=sys.stderr)
    replace_dir(args.out_dir, outputs, keep_files)


def exit_on_signal(signum, frame):
    """SIGTERM and SIGHUP end the program like Ctrl-C: the finally block in
    replace_dir puts the previous out_dir back."""
    raise SystemExit(128 + signum)


if __name__ == "__main__":
    signal.signal(signal.SIGTERM, exit_on_signal)
    signal.signal(signal.SIGHUP, exit_on_signal)
    try:
        main()
    except (OSError, ValueError) as e:
        sys.exit(f"reduce_capture.py: {e}")
