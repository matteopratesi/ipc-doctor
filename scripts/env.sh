# SPDX-License-Identifier: Apache-2.0
# Sourced by the other scripts. Each variable can be set in the environment.
#
# IPCD_SSH          command that runs its argument as a shell command on the target
# IPCD_SSH_TIMEOUT  seconds after which a remote command is stopped (default 120)
# IPCD_REMOTE_DIR   directory for the demo binaries and logs on the target
# QNX_ENV           QNX SDP environment script
#
# Exit status of the scripts: 1 for runtime errors, 2 for usage errors,
# bad values of these variables included.

IPCD_SSH=${IPCD_SSH:-$HOME/qnx-vm/vm-ssh.sh}
IPCD_SSH_TIMEOUT=${IPCD_SSH_TIMEOUT:-120}
IPCD_REMOTE_DIR=${IPCD_REMOTE_DIR:-/tmp/ipcd}
QNX_ENV=${QNX_ENV:-$HOME/qnx800/qnxsdp-env.sh}

IPCD_ROOT=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
IPCD_BUILD_DIR=$IPCD_ROOT/demo/build/x86_64
IPCD_PROGRAMS=(audio-srv config-srv demo-client mutex-demo)

ipcd_die() {
  printf '%s: %s\n' "${0##*/}" "$*" >&2
  exit 1
}

ipcd_die_usage() {
  printf '%s: %s\n' "${0##*/}" "$*" >&2
  exit 2
}

[[ $IPCD_SSH_TIMEOUT =~ ^[1-9][0-9]{0,5}$ ]] ||
  ipcd_die_usage "IPCD_SSH_TIMEOUT must be a whole number of seconds, 1 to 999999: $IPCD_SSH_TIMEOUT"

# The remote directory ends up in remote shell commands: allow only absolute
# paths made of [A-Za-z0-9._-] components, none of them . or ..
ipcd_path_re='^(/[A-Za-z0-9._-]+)+/?$'
ipcd_dots_re='(^|/)\.\.?(/|$)'
[[ $IPCD_REMOTE_DIR =~ $ipcd_path_re && ! $IPCD_REMOTE_DIR =~ $ipcd_dots_re ]] ||
  ipcd_die_usage "IPCD_REMOTE_DIR must be an absolute path of [A-Za-z0-9._-] components, without . or ..: $IPCD_REMOTE_DIR"
IPCD_REMOTE_DIR=${IPCD_REMOTE_DIR%/}
unset ipcd_path_re ipcd_dots_re

# Remote shell command that fails unless IPCD_REMOTE_DIR is a directory, not a
# symlink, owned by the SSH user and not writable by group or others. Programs
# and logs are written there as root: nobody else may plant links in it.
ipcd_dir_check="{ [ -d '$IPCD_REMOTE_DIR' ] && [ ! -L '$IPCD_REMOTE_DIR' ] && [ -O '$IPCD_REMOTE_DIR' ] && ls -ld '$IPCD_REMOTE_DIR' | grep -q '^d....-..-'; } ||
  { echo '$IPCD_REMOTE_DIR must be a directory owned by the SSH user and not writable by others (scripts/deploy-demo.sh creates it)' >&2; exit 1; }"

# Runs $1 as a shell command on the target, with stdin and stdout passed
# through, and stops it after IPCD_SSH_TIMEOUT seconds. Fails with a message
# if the command fails or times out.
# timeout(1) puts the command in its own process group, which Ctrl-C does not
# reach: the traps stop it, then end this subshell with the same signal.
ipcd_ssh() (
  (($# == 1)) || ipcd_die "ipcd_ssh: one remote command expected"
  command -v -- "$IPCD_SSH" >/dev/null || ipcd_die_usage "IPCD_SSH is not a command: $IPCD_SSH"

  pid=
  caught=
  on_signal() {
    caught=$1
    [[ -z $pid ]] || kill -TERM "$pid" 2>/dev/null || :
  }
  trap 'on_signal INT' INT
  trap 'on_signal TERM' TERM
  trap 'on_signal HUP' HUP

  timeout -k 5 "$IPCD_SSH_TIMEOUT" "$IPCD_SSH" "$1" <&0 &
  pid=$!
  rc=0
  wait "$pid" || rc=$?
  if [[ -n $caught ]]; then
    wait "$pid" || :
    trap - "$caught"
    kill -s "$caught" "$BASHPID"
    exit $((128 + $(kill -l "$caught")))
  fi
  case $rc in
    0) ;;
    124) ipcd_die "remote command timed out (IPCD_SSH_TIMEOUT=$IPCD_SSH_TIMEOUT): $1" ;;
    *) ipcd_die "remote command failed with exit status $rc: $1" ;;
  esac
)
