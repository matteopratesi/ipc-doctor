#!/usr/bin/env python3
# SPDX-License-Identifier: Apache-2.0
"""Reduce a raw pidin capture to the processes that the tests need.

Copies the header lines and whole process blocks, byte for byte, from
threads.txt, threads-v.txt, channels.txt and fds.txt. A missing file is
skipped.

Kept processes: those named with --keep (default: procnto-smp-instr, pidin
and the demo programs), plus, according to threads.txt, the processes that
a demo thread waits on and those that wait on a demo process.
"""

import argparse
import io
import re
import sys
from pathlib import Path

DEMOS = ("audio-srv", "config-srv", "demo-client", "mutex-demo")
DEFAULT_KEEP = ("procnto-smp-instr", "pidin") + DEMOS
FILES = ("threads.txt", "threads-v.txt", "channels.txt", "fds.txt")

PID_LINE = re.compile(rb" *(\d+) ")
FIRST_INT = re.compile(rb"\d+")
MUTEX_OWNER = re.compile(rb"\) (\d+)-\d+")


class Capture:
    def __init__(self, path):
        lines = io.BytesIO(path.read_bytes()).readlines()
        self.header = []
        self.blocks = []  # [pid, [lines]]
        for line in lines:
            m = PID_LINE.match(line)
            if m:
                pid = int(m.group(1))
                if self.blocks and self.blocks[-1][0] == pid:
                    self.blocks[-1][1].append(line)
                else:
                    self.blocks.append([pid, [line]])
            elif self.blocks and line.startswith(b"\t"):
                self.blocks[-1][1].append(line)
            elif not self.blocks:
                self.header.append(line)
            else:
                raise ValueError(f"{path}: unexpected line {line!r}")
        if not self.header:
            raise ValueError(f"{path}: no header line")
        head = self.header[-1]
        self.name_col = head.find(b"name")
        end = head.find(b"thread name")
        self.name_end = end if end > self.name_col else None
        if self.name_col < 0:
            raise ValueError(f"{path}: no name column in header")

    def name(self, block):
        """Process name without directories."""
        first = block[1][0]
        field = first[self.name_col:self.name_end].strip()
        return field.rsplit(b"/", 1)[-1].decode("ascii", "replace")


def wait_targets(threads):
    """(pid, target pid) for each REPLY, SEND or MUTEX thread in threads.txt."""
    head = threads.header[-1]
    state_col, blocked_col = head.find(b"STATE"), head.find(b"Blocked")
    if state_col < 0 or blocked_col < state_col:
        raise ValueError("threads.txt: no STATE or Blocked column")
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


def main():
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--keep", action="append", metavar="NAME",
                        help="process name to keep; repeatable")
    parser.add_argument("raw_dir", type=Path)
    parser.add_argument("out_dir", type=Path)
    args = parser.parse_args()

    if args.raw_dir.resolve() == args.out_dir.resolve():
        parser.error("raw_dir and out_dir must differ")
    threads_path = args.raw_dir / "threads.txt"
    if not threads_path.is_file():
        parser.error(f"{threads_path} not found")
    keep = set(args.keep or DEFAULT_KEEP)

    threads = Capture(threads_path)
    demo_pids = {b[0] for b in threads.blocks if threads.name(b) in DEMOS}
    connected = set()
    for pid, target in wait_targets(threads):
        if pid in demo_pids:
            connected.add(target)
        if target in demo_pids:
            connected.add(pid)

    args.out_dir.mkdir(parents=True, exist_ok=True)
    for name in FILES:
        src = args.raw_dir / name
        if not src.is_file():
            continue
        cap = Capture(src)
        kept = [b for b in cap.blocks if cap.name(b) in keep or b[0] in connected]
        out = b"".join(cap.header) + b"".join(line for b in kept for line in b[1])
        (args.out_dir / name).write_bytes(out)
        names = sorted({cap.name(b) for b in kept})
        print(f"{name}: kept {len(kept)} of {len(cap.blocks)} blocks: {' '.join(names)}",
              file=sys.stderr)


if __name__ == "__main__":
    try:
        main()
    except (OSError, ValueError) as e:
        sys.exit(f"reduce_capture.py: {e}")
