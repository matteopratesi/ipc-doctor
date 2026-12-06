#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Saves raw pidin output from the target into captures/raw/<name>/.
# The directory is replaced only when every command succeeds.
# Usage: scripts/capture.sh <name>
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

(($# == 1)) && [[ $1 =~ ^[a-z0-9][a-z0-9-]*$ ]] ||
  ipcd_die_usage "usage: ${0##*/} <name>, with name made of [a-z0-9-]"

raw=$IPCD_ROOT/captures/raw
out=$raw/$1
mkdir -p "$raw"
work=$(mktemp -d "$raw/.$1.XXXXXX")
cleanup() {
  # Put the previous capture back if the swap below was interrupted. If that
  # fails too, keep the work directory: it holds the only copy.
  if [[ -e $work/old && ! -e $out && ! -L $out ]] && ! mv -T -- "$work/old" "$out"; then
    echo "${0##*/}: previous capture left in $work/old" >&2
    return
  fi
  rm -rf -- "$work"
}
trap cleanup EXIT
mkdir "$work/new"

# $1: file name, $2: remote command.
capture() {
  ipcd_ssh "$2" </dev/null >"$work/new/$1"
  [[ -s $work/new/$1 ]] || ipcd_die "no output from: $2"
}

capture threads.txt 'pidin -F "%a %b %N %h %J %B"'
# The command of the tool, in RemoteScript.kt: keep the two the same.
capture threads-v.txt 'pidin -v -F "%a %b %N %h %J %60B"'
capture channels.txt 'pidin channels'
# pidin fds may block on a deadlocked server. A timeout fails the capture:
# an incomplete fds.txt cannot become test data.
# shellcheck disable=SC2016 # $? is expanded on the target.
capture fds.txt 'timeout 5 pidin fds || { echo "pidin fds: exit status $? (124: timeout)" >&2; exit 1; }'

if [[ -e $out || -L $out ]]; then
  mv -T -- "$out" "$work/old"
fi
mv -T -- "$work/new" "$out"
echo "saved $out"
