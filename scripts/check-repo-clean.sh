#!/usr/bin/env bash
# SPDX-License-Identifier: Apache-2.0
#
# Fails if a tracked file is a binary, an archive or a disk image, a symlink
# or a submodule, contains a QNX SDP header, a secret or a personal path, or
# is larger than 1 MiB outside vendor/.
#
# Usage: scripts/check-repo-clean.sh [<commit>]
# Without <commit> it checks the index, and the work tree copy of the files
# added with git add -N.
# Exit status: 0 clean, 1 not clean or error, 2 usage error.
set -euo pipefail

if (($# > 1)); then
  echo "usage: ${0##*/} [<commit>]" >&2
  exit 2
fi
if ! top=$(git rev-parse --show-toplevel); then
  echo "check-repo-clean: run it inside a git work tree" >&2
  exit 2
fi
cd "$top"
if (($# == 1)) && ! git rev-parse --verify --quiet "$1^{commit}" >/dev/null; then
  echo "check-repo-clean: not a commit: $1" >&2
  exit 2
fi

max_bytes=$((1024 * 1024))
binary_re='ELF|archive|compressed data|disk image|boot sector|filesystem data|QCOW'
allowed_binaries=('gradle/wrapper/gradle-wrapper.jar')

# Name, grep options and pattern of each check. The patterns are written so
# that this script does not match itself.
qnx_re='QNXLicens[e]C|QNXtpLicens[e]C|confidential information of QN[X]'
qnx_re+='|(QNX Software Systems|BlackBerry Limited)\. All Rights Reserve[d]'
qnx_re+='|Copyrigh[t].*(BlackBerry|QNX Software)'
checks=(
  'QNX SDP header' -i "$qnx_re"
  'private key' '' 'BEGIN [A-Z ]*PRIVATE KE[Y]'
  'GitHub token' '' 'gh[oprsu]_[A-Za-z0-9]{20}|github_pa[t]_'
  'personal path' '' '(^|[^[:alnum:]_.~-])/hom[e]/'
)

entries() {
  if (($# == 1)); then
    git ls-tree -r -z --format='%(objectmode) %(objectname)%x09%(path)' "$1"
  else
    git ls-files -z --format='%(objectmode) %(objectname)%x09%(path)'
  fi
}

# Files added with git add -N: their index entry is an empty blob.
intent_to_add() {
  if (($# == 0)); then
    git diff --no-color --no-ext-diff --no-renames --name-only -z --diff-filter=A
  fi
}

is_intent_to_add() {
  local p
  for p in "${added_with_n[@]}"; do
    [[ $p == "$1" ]] && return 0
  done
  return 1
}

# $1: blob or file, $2: object name or path.
content() {
  if [[ $1 == blob ]]; then
    git cat-file blob "$2"
  else
    cat -- "$2"
  fi
}

# Subshells, so that pipefail does not turn an early exit of file or grep
# into a failure.
file_type() (
  set +o pipefail
  content "$1" "$2" | file -b -
)
file_encoding() (
  set +o pipefail
  content "$1" "$2" | file -b --mime-encoding -
)
file_matches() (
  set +o pipefail
  content "$1" "$2" | grep -Eaq ${3:+"$3"} -- "$4"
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

mapfile -t -d '' added_with_n < <(intent_to_add "$@")
wait "$!" || { echo "check-repo-clean: cannot list the files added with git add -N" >&2; exit 1; }

checked=0
while IFS=$'\t' read -r -d '' meta path; do
  read -r mode oid <<<"$meta"
  checked=$((checked + 1))
  case $mode in
    100644 | 100755) ;;
    120000) flag "$path" "symlink"; continue ;;
    160000) flag "$path" "submodule"; continue ;;
    *) flag "$path" "unexpected mode $mode"; continue ;;
  esac

  kind=blob src=$oid
  if is_intent_to_add "$path"; then
    if [[ -L $path || ! -f $path ]]; then
      flag "$path" "added with git add -N, not a regular file in the work tree"
      continue
    fi
    kind=file src=$path
  fi

  if [[ $kind == blob ]]; then
    size=$(git cat-file -s "$oid")
  else
    size=$(wc -c <"$path")
  fi
  if ((size > max_bytes)) && [[ /$path != */vendor/* ]]; then
    flag "$path" "larger than 1 MiB outside vendor/"
  fi
  if ((size > 0)) && ! is_allowed_binary "$path" &&
    { [[ $(file_encoding "$kind" "$src") == binary ]] || [[ $(file_type "$kind" "$src") =~ $binary_re ]]; }; then
    flag "$path" "binary, archive or disk image"
  fi
  for ((i = 0; i < ${#checks[@]}; i += 3)); do
    if file_matches "$kind" "$src" "${checks[i + 1]}" "${checks[i + 2]}"; then
      flag "$path" "${checks[i]}"
    fi
  done
done < <(entries "$@")
wait "$!" || { echo "check-repo-clean: cannot list the files" >&2; exit 1; }

if ((failed)); then
  echo "check-repo-clean: FAILED" >&2
  exit 1
fi
echo "check-repo-clean: ok ($checked files)"
