#!/bin/bash
# SPDX-License-Identifier: Apache-2.0
# apply.sh: the optional patches of the framework, committed to the projects of
# an Android tree (patches/PROJECT/*.patch). Run after each repo sync; patches
# applied already are left alone. ANDROID_BUILD_TOP, or three levels above.
set -e
HERE=$(cd "$(dirname "$0")" && pwd)
TOP=${ANDROID_BUILD_TOP:-$(cd "$HERE/../../.." && pwd)}
[ -e "$TOP/build/envsetup.sh" ] || { echo "$TOP: not an Android tree" >&2; exit 1; }

cd "$HERE"
find . -name '*.patch' | sort | while read -r patch; do
	project=$(dirname "${patch#./}")
	if git -C "$TOP/$project" apply --check -R "$HERE/$patch" 2>/dev/null; then
		echo "$project: $(basename "$patch") already applied"
	else
		git -C "$TOP/$project" am "$HERE/$patch" || {
			git -C "$TOP/$project" am --abort
			echo "$project: $(basename "$patch") does not apply" >&2
			exit 1
		}
	fi
done
