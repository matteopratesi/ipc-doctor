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

# CDPATH would make cd print the directory, and IPCD_ROOT would get two lines.
IPCD_ROOT=$(CDPATH='' cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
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

# Remote shell script, run with sh -s, that exits with 1 unless no other user
# can change what is written to IPCD_REMOTE_DIR as root. It walks the path
# from /, one entry at a time, and follows each symlink by hand: the symlink
# must point to an absolute path without .., and the walk starts again from /
# along that path. Every entry met, symlinks included, must belong to root or
# to the SSH user. Directories must not be writable by group or others unless
# sticky, like /tmp; the last one must not be writable by them at all. A
# symlink must not be in a directory that group or others can write, even a
# sticky one: on QNX 8.0 other users can remove or rename a root symlink in
# /tmp. With IPCD_CREATE=1 in its environment it creates a missing directory
# with mode 755, after the directory that holds it has passed the checks.
ipcd_dir_check="d='$IPCD_REMOTE_DIR'
$(
  cat <<'EOF'
uid=$(id -u) || exit 1
dir_bad() {
  echo "refusing $d: $*" >&2
  exit 1
}
# $1: path entry, $2: 1 for the last directory. ls -ldn does not follow a
# symlink in the last entry. Sets shared to 1 for a sticky directory that
# group or others can write.
dir_entry() {
  info=$(ls -ldn "$1") || exit 1
  mode=${info%% *}
  owner=$(printf '%s\n' "$info" | awk '{ print $3 }')
  [ "$owner" = 0 ] || [ "$owner" = "$uid" ] || dir_bad "$1 belongs to uid $owner"
  shared=
  case $mode in
    l*) ;;
    ?????w????* | ????????w?*)
      [ "$2" != 1 ] || dir_bad "$1 is writable by group or others"
      case $mode in
        ?????????[tT]*) shared=1 ;;
        *) dir_bad "$1 is writable by group or others and not sticky" ;;
      esac
      ;;
  esac
}
dir_entry /
root_shared=$shared
cur=
cur_shared=$root_shared
todo=${d#/}
hops=0
while [ -n "$todo" ]; do
  name=${todo%%/*}
  case $todo in
    */*) todo=${todo#*/} ;;
    *) todo= ;;
  esac
  case $name in
    '' | .) continue ;;
    ..) dir_bad "a symlink target goes through .." ;;
  esac
  p=$cur/$name
  if [ ! -L "$p" ] && [ ! -e "$p" ]; then
    [ "${IPCD_CREATE-}" = 1 ] || dir_bad "$p does not exist, scripts/deploy-demo.sh creates it"
    mkdir -m 755 "$p" || exit 1
  fi
  dir_entry "$p"
  if [ -L "$p" ]; then
    [ -z "$cur_shared" ] || dir_bad "$p is a symlink in a directory that group or others can write"
    # The . keeps any newline at the end of the target, which $( ) would drop.
    target=$(readlink "$p" && echo .) || exit 1
    target=${target%?.}
    case $target in
      /*) ;;
      *) dir_bad "$p points to a relative path" ;;
    esac
    hops=$((hops + 1))
    [ "$hops" -le 16 ] || dir_bad "too many symlinks"
    todo=${target#/}${todo:+/$todo}
    cur=
    cur_shared=$root_shared
  else
    [ -d "$p" ] || dir_bad "$p is not a directory"
    cur=$p
    cur_shared=$shared
  fi
done
dir_entry "${cur:-/}" 1
EOF
)"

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
  # Messages show the first line of a multi-line command.
  cmd=${1%%$'\n'*}
  [[ $cmd == "$1" ]] || cmd+=" ..."
  case $rc in
    0) ;;
    124) ipcd_die "remote command timed out (IPCD_SSH_TIMEOUT=$IPCD_SSH_TIMEOUT): $cmd" ;;
    *) ipcd_die "remote command failed with exit status $rc: $cmd" ;;
  esac
)
