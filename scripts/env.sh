# SPDX-License-Identifier: Apache-2.0
# Sourced by the other scripts. Each variable can be set in the environment.
#
# IPCD_SSH         command that runs its arguments as a shell command on the target
# IPCD_REMOTE_DIR  directory for the demo binaries and logs on the target
# QNX_ENV          QNX SDP environment script
#
# Exit status of the scripts: 1 for runtime errors, 2 for usage errors,
# bad values of these variables included.

IPCD_SSH=${IPCD_SSH:-$HOME/qnx-vm/vm-ssh.sh}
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

# The remote directory ends up in remote shell commands: allow only absolute
# paths made of [A-Za-z0-9._-] components, none of them . or ..
ipcd_path_re='^(/[A-Za-z0-9._-]+)+/?$'
ipcd_dots_re='(^|/)\.\.?(/|$)'
[[ $IPCD_REMOTE_DIR =~ $ipcd_path_re && ! $IPCD_REMOTE_DIR =~ $ipcd_dots_re ]] ||
  ipcd_die_usage "IPCD_REMOTE_DIR must be an absolute path of [A-Za-z0-9._-] components, without . or ..: $IPCD_REMOTE_DIR"
IPCD_REMOTE_DIR=${IPCD_REMOTE_DIR%/}
unset ipcd_path_re ipcd_dots_re

ipcd_remote() {
  "$IPCD_SSH" "$@" </dev/null
}
