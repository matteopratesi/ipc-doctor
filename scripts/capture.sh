#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Saves raw pidin output from the target into captures/raw/<name>/.
# Usage: scripts/capture.sh <name>
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

(($# == 1)) && [[ $1 =~ ^[a-z0-9][a-z0-9-]*$ ]] ||
  ipcd_die_usage "usage: ${0##*/} <name>, with name made of [a-z0-9-]"

out=$IPCD_ROOT/captures/raw/$1
remote_fds=$IPCD_REMOTE_DIR/capture-fds.txt
mkdir -p "$out"

ipcd_remote 'pidin -F "%a %b %N %h %J %B"' >"$out/threads.txt"
ipcd_remote 'pidin -v -F "%a %b %N %h %J %B"' >"$out/threads-v.txt"
ipcd_remote 'pidin channels' >"$out/channels.txt"
# pidin fds goes last and under timeout: it may block on a deadlocked server.
rc=$(ipcd_remote "timeout 5 pidin fds >'$remote_fds'; echo \$?")
ipcd_remote "cat '$remote_fds' && rm -f '$remote_fds'" >"$out/fds.txt"
printf '%s\n' "$rc" >"$out/fds.rc"
[[ $rc == 0 ]] || echo "${0##*/}: pidin fds exit status $rc (124: timeout)" >&2
echo "saved $out"
