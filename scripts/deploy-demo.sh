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

# Checks the path to IPCD_REMOTE_DIR and creates the directories missing on it.
ipcd_ssh "IPCD_CREATE=1 sh -s" <<<"$ipcd_dir_check"

# mktemp creates the staging file and fails on an existing entry, so the write
# cannot follow a planted symlink.
for prog in "${IPCD_PROGRAMS[@]}"; do
  src=$IPCD_BUILD_DIR/$prog
  dest=$IPCD_REMOTE_DIR/$prog
  # shellcheck disable=SC2016 # $t is expanded on the target.
  ipcd_ssh "t=\$(mktemp '$IPCD_REMOTE_DIR/.$prog.XXXXXX') || exit 1
if cat >\"\$t\" && chmod 755 \"\$t\" && mv -f \"\$t\" '$dest'; then exit 0; fi
rm -f \"\$t\"
exit 1" <"$src"
  want=$(md5sum <"$src")
  got=$(ipcd_ssh "md5sum <'$dest'" </dev/null)
  [[ ${want%% *} == "${got%% *}" ]] || ipcd_die "checksum mismatch: $dest"
  echo "deployed $dest"
done
