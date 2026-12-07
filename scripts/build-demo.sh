#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
# Builds the demo programs with qcc into demo/build/x86_64/.
# Usage: scripts/build-demo.sh [make arguments]
set -euo pipefail
. "$(dirname "${BASH_SOURCE[0]}")/env.sh"

[[ -r $QNX_ENV ]] || ipcd_die "QNX SDP environment not found: $QNX_ENV (set QNX_ENV)"
# shellcheck source=/dev/null
. "$QNX_ENV" >/dev/null
# make has printed why. It exits with 2 on errors: 2 is for usage errors here.
make -C "$IPCD_ROOT/demo" "$@" || exit 1
