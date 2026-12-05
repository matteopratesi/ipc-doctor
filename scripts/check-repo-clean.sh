#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Fails if a tracked file is a binary or a disk image, contains a QNX SDP
# header, a secret or a personal path, or is larger than 1 MiB outside vendor/.
#
# Usage: scripts/check-repo-clean.sh [<commit>]
# Without <commit> it checks the index.
# Exit status: 0 clean, 1 not clean or error, 2 usage error.
set -euo pipefail

if (($# > 1)); then
  echo "usage: ${0##*/} [<commit>]" >&2
  exit 2
fi
if (($# == 1)) && ! git rev-parse --verify --quiet "$1^{commit}" >/dev/null; then
  echo "not a commit: $1" >&2
  exit 2
fi

cd "$(git rev-parse --show-toplevel)"

max_bytes=$((1024 * 1024))
binary_re='ELF|archive|compressed data|disk image|boot sector|filesystem data|QCOW'
allowed_binaries=('gradle/wrapper/gradle-wrapper.jar')

# The patterns are written so that this script does not match itself.
names=('QNX SDP header' 'private key' 'GitHub token' 'personal path')
patterns=(
  'QNXLicens[e]C|QNX Software Systems\. All Rights Reserve[d]'
  'BEGIN [A-Z ]*PRIVATE KE[Y]'
  'gh[oprsu]_[A-Za-z0-9]{20}|github_pa[t]_'
  '(^|[^[:alnum:]_.~-])/hom[e]/'
)

entries() {
  if (($# == 1)); then
    git ls-tree -r -z --format='%(objecttype) %(objectname)%x09%(path)' "$1"
  else
    git ls-files -z --format='%(objecttype) %(objectname)%x09%(path)'
  fi
}

# Subshells, so that pipefail does not turn an early exit of file or grep
# into a failure.
blob_type() (
  set +o pipefail
  git cat-file blob "$1" | file -b -
)
blob_matches() (
  set +o pipefail
  git cat-file blob "$1" | grep -Eaq -- "$2"
)

is_allowed_binary() {
  local allowed
  for allowed in "${allowed_binaries[@]}"; do
    [[ $1 == "$allowed" ]] && return 0
  done
  return 1
}

failed=0
flag() {
  printf '%s: %s\n' "$1" "$2" >&2
  failed=1
}

checked=0
while IFS=$'\t' read -r -d '' meta path; do
  read -r type oid <<<"$meta"
  [[ $type == blob ]] || continue
  checked=$((checked + 1))

  size=$(git cat-file -s "$oid")
  if ((size > max_bytes)) && [[ /$path != */vendor/* ]]; then
    flag "$path" "larger than 1 MiB outside vendor/"
  fi
  if ! is_allowed_binary "$path" && [[ $(blob_type "$oid") =~ $binary_re ]]; then
    flag "$path" "binary, archive or disk image"
  fi
  for i in "${!names[@]}"; do
    if blob_matches "$oid" "${patterns[i]}"; then
      flag "$path" "${names[i]}"
    fi
  done
done < <(entries "$@")
wait "$!" || { echo "check-repo-clean: cannot list the files" >&2; exit 1; }

if ((failed)); then
  echo "check-repo-clean: FAILED" >&2
  exit 1
fi
echo "check-repo-clean: ok ($checked files)"
