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

ipcd_ssh 'pidin -F "%a %b %N %h %J %B"' </dev/null >"$out/threads.txt"
ipcd_ssh 'pidin -v -F "%a %b %N %h %J %B"' </dev/null >"$out/threads-v.txt"
ipcd_ssh 'pidin channels' </dev/null >"$out/channels.txt"
# pidin fds goes last and under timeout: it may block on a deadlocked server.
rc=$(ipcd_ssh "timeout 5 pidin fds >'$remote_fds'; echo \$?" </dev/null)
ipcd_ssh "cat '$remote_fds' && rm -f '$remote_fds'" </dev/null >"$out/fds.txt"
printf '%s\n' "$rc" >"$out/fds.rc"
[[ $rc == 0 ]] || echo "${0##*/}: pidin fds exit status $rc (124: timeout)" >&2
echo "saved $out"
