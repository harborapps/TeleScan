#!/bin/bash
# Keeps the latest build log and test screenshots on the ci-report branch: report.sh <folder> <name>
set -e; [ -d "$1" ] || exit 0; U="https://x-access-token:$GH_TOKEN@github.com/$GITHUB_REPOSITORY"; T=$(mktemp -d)
for i in 1 2 3; do rm -rf $T/r; git clone -q --depth 1 -b ci-report "$U" $T/r 2>/dev/null || { mkdir -p $T/r; git -C $T/r init -q -b ci-report; git -C $T/r remote add origin "$U"; }
  rm -rf "$T/r/$2"; cp -r "$1" "$T/r/$2"; cd $T/r; git add -A; git -c user.name=ci -c user.email=ci@users.noreply.github.com commit -q -m "$2 $GITHUB_SHA" || exit 0; git push -q origin ci-report && exit 0; cd - >/dev/null; sleep 4; done
