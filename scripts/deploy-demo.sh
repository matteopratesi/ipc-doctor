#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Copies the demo programs to IPCD_REMOTE_DIR on the target and checks them.
# Usage: scripts/deploy-demo.sh
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

(($# == 0)) || ipcd_die_usage "usage: ${0##*/}"

for prog in "${IPCD_PROGRAMS[@]}"; do
  [[ -f $IPCD_BUILD_DIR/$prog ]] || ipcd_die "missing $IPCD_BUILD_DIR/$prog: run scripts/build-demo.sh"
done

ipcd_ssh "mkdir -p '$IPCD_REMOTE_DIR' && $ipcd_dir_check" </dev/null

for prog in "${IPCD_PROGRAMS[@]}"; do
  src=$IPCD_BUILD_DIR/$prog
  dest=$IPCD_REMOTE_DIR/$prog
  ipcd_ssh "rm -f '$dest.new' && cat >'$dest.new' && chmod 755 '$dest.new' && mv -f '$dest.new' '$dest'" <"$src"
  want=$(md5sum <"$src")
  got=$(ipcd_ssh "md5sum <'$dest'" </dev/null)
  [[ ${want%% *} == "${got%% *}" ]] || ipcd_die "checksum mismatch: $dest"
  echo "deployed $dest"
done
