#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Starts a demo scenario on the target and waits for its expected state.
# Each start stops the previous scenario first.
# Usage: scripts/scenario.sh ok-idle|slow-chain|msg-deadlock|mutex-deadlock|mixed-deadlock|stop|status
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

usage() {
  echo "usage: ${0##*/} ok-idle|slow-chain|msg-deadlock|mutex-deadlock|mixed-deadlock|stop|status" >&2
  exit 2
}

(($# == 1)) || usage
case $1 in
  ok-idle | slow-chain | msg-deadlock | mutex-deadlock | mixed-deadlock | stop | status) ;;
  *) usage ;;
esac

# Runs on the target (ksh as sh). $1: remote directory, $2: action.
remote_script() {
  cat <<'EOF'
set -u
dir=$1
action=$2
demos='config-srv|audio-srv|demo-client|mutex-demo'

fail() {
  echo "scenario: $*" >&2
  exit 1
}

# The remote shell has no pipefail: pidin output goes through a variable, so
# that a pidin failure is not read as "no threads".

# "name thread STATE" for every thread. Demo thread names have no spaces.
states() {
  out=$(pidin -F '%N %h %J') || return 1
  printf '%s\n' "$out" | awk 'NR > 1 { print $1, $2, $3 }'
}

show() {
  out=$(pidin -F '%a %b %N %h %J %B') || fail "pidin failed"
  printf '%s\n' "$out" | awk -v re="^($demos)\$" 'NR == 1 || $3 ~ re'
}

running() {
  st=$(states) || return 1
  printf '%s\n' "$st" | awk -v re="^($demos)\$" '$1 ~ re { print $1 }' | sort -u
}

start() {
  prog=$1
  shift
  [ -x "$dir/$prog" ] || fail "$dir/$prog missing: run scripts/deploy-demo.sh"
  # A new log file: the write does not follow an entry already in $dir.
  rm -f "$dir/$prog.log" || fail "cannot remove $dir/$prog.log"
  nohup "$dir/$prog" ${1+"$@"} >"$dir/$prog.log" 2>&1 </dev/null &
}

wait_name() {
  n=0
  until [ -e "/dev/name/local/$1" ]; do
    n=$((n + 1))
    [ "$n" -le 50 ] || fail "$1 not registered, see $dir/*.log"
    sleep 0.2
  done
}

# Each argument is an ERE that must match a whole "name thread STATE" line.
wait_states() {
  n=0
  while :; do
    now=$(states) || fail "pidin failed"
    missing=
    for re in "$@"; do
      if ! printf '%s\n' "$now" | grep -Eqx "$re"; then
        missing=$re
        break
      fi
    done
    [ -z "$missing" ] && return 0
    n=$((n + 1))
    if [ "$n" -gt 50 ]; then
      show >&2
      fail "state not reached: $missing"
    fi
    sleep 0.2
  done
}

# A thread REPLY-blocked on a demo server keeps the signal pending until the
# server replies or exits: every demo gets the signal before the wait.
stop_demos() {
  for sig in TERM KILL; do
    for prog in config-srv audio-srv demo-client mutex-demo; do
      slay -f -Q -s "SIG$sig" "$prog"
    done
    n=0
    while :; do
      r=$(running) || fail "pidin failed"
      [ -z "$r" ] && return 0
      [ "$n" -lt 25 ] || break
      n=$((n + 1))
      sleep 0.2
    done
  done
  show >&2
  fail "still running after SIGKILL; restart the VM"
}

case $action in
stop)
  stop_demos
  ;;
status)
  show
  ;;
ok-idle)
  stop_demos
  start audio-srv
  wait_name ipcd-audio
  start config-srv --mode fixed
  wait_name ipcd-config
  wait_states 'audio-srv rx-0 RECEIVE' 'config-srv rx-0 RECEIVE'
  ;;
slow-chain)
  stop_demos
  start audio-srv --threads 2
  wait_name ipcd-audio
  start config-srv --mode fixed --delay-ms 20000
  wait_name ipcd-config
  start demo-client play
  wait_states 'demo-client main REPLY' 'audio-srv rx-[01] REPLY' \
    'audio-srv rx-[01] RECEIVE' 'config-srv rx-0 NANOSLEEP'
  ;;
msg-deadlock)
  stop_demos
  start audio-srv
  wait_name ipcd-audio
  start config-srv --mode buggy
  wait_name ipcd-config
  start demo-client play-hires
  wait_states 'demo-client main REPLY' 'audio-srv rx-0 REPLY' 'config-srv rx-0 SEND'
  ;;
mutex-deadlock)
  stop_demos
  start mutex-demo
  wait_states 'mutex-demo main JOIN' 'mutex-demo worker-ab MUTEX' \
    'mutex-demo [^ ]*abcdefghij MUTEX'
  ;;
mixed-deadlock)
  stop_demos
  start audio-srv --threads 3 --lock-across-send
  wait_name ipcd-audio
  start config-srv --mode buggy
  wait_name ipcd-config
  start demo-client play-hires
  wait_states 'demo-client main REPLY' 'audio-srv rx-[0-2] REPLY' \
    'audio-srv rx-[0-2] MUTEX' 'audio-srv rx-[0-2] RECEIVE' 'config-srv rx-0 REPLY'
  ;;
esac
[ "$action" = stop ] || [ "$action" = status ] || show
EOF
}

# Starting a scenario writes logs to the remote directory: check it first.
{
  case $1 in
    stop | status) ;;
    *) printf '%s\n' "$ipcd_dir_check" ;;
  esac
  remote_script
} | ipcd_ssh "sh -s -- '$IPCD_REMOTE_DIR' '$1'"
