#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Runs the demo on the target: the scenarios, a request, check, and watch
# with its page, one step for each line read from standard input. At the end
# of the input the steps go on without a pause. It does not start the target,
# build anything or open a browser.
# Usage: scripts/demo.sh [--dry-run] [--short] [--http-port <n>]
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

TOOL=build/install/ipcdoctor/bin/ipcdoctor
# Tries, and the pause between two of them in seconds, of the waits for the
# target and for the end of watch after SIGTERM.
TARGET_TRIES=30
TARGET_PAUSE=2
STOP_TRIES=100
STOP_PAUSE=0.2
# Seconds that watch has to print the address of its page.
PAGE_TIMEOUT=20
# Seconds after which a probe of the target is stopped, unless IPCD_SSH_TIMEOUT
# is lower: a probe that does not end counts as a failed try.
PROBE_TIMEOUT=10

usage() {
  echo "usage: ${0##*/} [--dry-run] [--short] [--http-port <n>]"
}

dry_run=
short=
port=8787
while (($# > 0)); do
  case $1 in
    --dry-run) dry_run=1 ;;
    --short) short=1 ;;
    --http-port)
      (($# > 1)) || ipcd_die_usage "$(usage)"
      port=$2
      shift
      ;;
    -h | --help)
      usage
      exit 0
      ;;
    *) ipcd_die_usage "$(usage)" ;;
  esac
  shift
done
# The pattern comes first: (( )) would evaluate any expression in $port.
if ! [[ $port =~ ^[1-9][0-9]{3,4}$ ]] || ((port < 1024 || port > 65535)); then
  ipcd_die_usage "--http-port must be a number from 1024 to 65535: $port"
fi

watch_pid=
# The read side of the standard output of that watch.
watch_fd=
scenario_on=
first=1

# Stops only what this script started: its own watch, by pid, and the
# scenario. Ignores the signals, so that a second Ctrl-C does not cut it short.
cleanup() {
  trap '' HUP INT TERM
  stop_watch
  if [[ -n $scenario_on ]]; then
    "$IPCD_ROOT/scripts/scenario.sh" stop </dev/null || :
  fi
}
trap cleanup EXIT
trap 'exit 129' HUP
trap 'exit 130' INT
trap 'exit 143' TERM

# On SIGTERM watch stops its child and closes its page, within bounds of its
# own. A watch still running after the tries gets SIGKILL. The read side of
# its standard output is closed once it has exited.
stop_watch() {
  local i
  if [[ -n $watch_pid ]]; then
    kill -TERM "$watch_pid" 2>/dev/null || :
    for ((i = 0; i < STOP_TRIES; i++)); do
      kill -0 "$watch_pid" 2>/dev/null || break
      sleep "$STOP_PAUSE"
    done
    if ((i == STOP_TRIES)); then
      kill -KILL "$watch_pid" 2>/dev/null || :
    fi
    wait "$watch_pid" 2>/dev/null || :
    watch_pid=
  fi
  if [[ -n $watch_fd ]]; then
    exec {watch_fd}<&-
    watch_fd=
  fi
}

# Whether a process accepts connections on the port of the page.
port_answers() {
  # shellcheck disable=SC2016 # $1 is expanded by the inner bash.
  timeout 5 bash -c 'exec 3<>"/dev/tcp/127.0.0.1/$1"' _ "$port" 2>/dev/null
}

# sshd may not answer yet on a target that has just started. Each try has a
# short limit of its own, so that a target that never answers is given up
# within a few minutes.
wait_for_target() {
  local i limit=$((IPCD_SSH_TIMEOUT < PROBE_TIMEOUT ? IPCD_SSH_TIMEOUT : PROBE_TIMEOUT))
  for ((i = 1; i <= TARGET_TRIES; i++)); do
    if IPCD_SSH_TIMEOUT=$limit ipcd_ssh true </dev/null 2>/dev/null; then
      return 0
    fi
    if ((i == 1)); then
      echo 'waiting for the target'
    fi
    if ((i < TARGET_TRIES)); then
      sleep "$TARGET_PAUSE"
    fi
  done
  ipcd_die 'target not reachable through IPCD_SSH'
}

check_ready() {
  [[ -f $IPCD_ROOT/$TOOL && -x $IPCD_ROOT/$TOOL ]] ||
    ipcd_die 'host tool not built: run ./gw installDist'
  command -v -- "$IPCD_SSH" >/dev/null || ipcd_die_usage 'IPCD_SSH is not a command'
  if port_answers; then
    ipcd_die "port $port is in use"
  fi
  wait_for_target
}

# ipcd_ssh passes its standard input to the target, which would take the lines
# meant for the pauses: every remote command here reads /dev/null.
start_scenario() {
  scenario_on=1
  "$IPCD_ROOT/scripts/scenario.sh" "$1" </dev/null
}

on_target() {
  ipcd_ssh "$1" </dev/null
}

# A process substitution of a script, like a command in its background,
# starts with SIGINT ignored: stop_watch uses SIGTERM. With exec, $! is the pid
# of watch itself. The port is tried first: a page that answers there is not
# that of this watch. watch prints the address of its page on standard output
# once the page listens, and nothing else there: the script waits for that
# line. An end of file means that watch exited, after saying why.
start_watch() {
  local line status=0
  if port_answers; then
    ipcd_die "port $port is in use"
  fi
  exec {watch_fd}< <(exec "$IPCD_ROOT/$TOOL" watch --ssh-command "$IPCD_SSH" --http-port "$port" </dev/null)
  watch_pid=$!
  IFS= read -r -t "$PAGE_TIMEOUT" -u "$watch_fd" line || status=$?
  if ((status > 128)); then
    ipcd_die "no page on port $port"
  fi
  ((status == 0)) || ipcd_die 'watch exited'
  [[ $line == "http://127.0.0.1:$port/" ]] || ipcd_die "watch did not print http://127.0.0.1:$port/"
  echo "open $line"
}

# check exits with 1 when it finds a deadlock, as it must after msg-deadlock.
check_target() {
  local status=0
  "$IPCD_ROOT/$TOOL" check --ssh-command "$IPCD_SSH" </dev/null || status=$?
  echo "exit=$status"
  ((status == 1)) || ipcd_die "check exited with $status, not 1"
}

stop_all() {
  "$IPCD_ROOT/scripts/scenario.sh" stop </dev/null
  scenario_on=
  stop_watch
}

# Prints the number $1 and the title $2 of a step and $3, its command as one
# would type it, then runs the other arguments, unless it is a dry run. Before
# each step but the first it waits for a line on standard input.
step() {
  local n=$1 title=$2 shown=$3
  shift 3
  if [[ -z $dry_run && -z $first ]]; then
    echo 'Press Enter for the next step.'
    read -r _ || :
  fi
  first=
  printf '== %s. %s\n$ %s\n' "$n" "$title" "$shown"
  [[ -n $dry_run ]] || "$@"
}

# Printed as written: the value of IPCD_SSH is a path on this machine. Steps 2
# and 8 name watch by its pid: in the shell where one types them, %1 can be
# another job.
# shellcheck disable=SC2016
ssh_var='"$IPCD_SSH"'
play="$IPCD_REMOTE_DIR/demo-client play"

[[ -n $dry_run ]] || check_ready
step 1 'Start the two servers' './scripts/scenario.sh ok-idle' start_scenario ok-idle
step 2 'Watch the target' "$TOOL watch --ssh-command $ssh_var --http-port $port & watch_pid=\$!" start_watch
step 3 'A request that works' "$ssh_var '$play'" on_target "$play"
[[ -n $short ]] ||
  step 4 'A slow server is not a deadlock' './scripts/scenario.sh slow-chain' start_scenario slow-chain
step 5 'Two servers that send to each other' './scripts/scenario.sh msg-deadlock' start_scenario msg-deadlock
step 6 'The same answer for a script' "$TOOL check --ssh-command $ssh_var; echo \"exit=\$?\"" check_target
[[ -n $short ]] ||
  step 7 'A mutex held across a send' './scripts/scenario.sh mixed-deadlock' start_scenario mixed-deadlock
step 8 'Stop' "./scripts/scenario.sh stop; kill \"\$watch_pid\"" stop_all
