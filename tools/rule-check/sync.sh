#!/usr/bin/env bash
# Publish the exact client sources with the checker; the app repository need not be public.
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
source_dir=$here/../../app/src/main/java/com/taplus/enhance/copydirect
out=$1/.github/rule-check
mkdir -p "$out/fixtures"
cp "$source_dir"/{RuleFormat,RuleTemplate,WebUrlWords}.kt "$here"/CheckRules.kt "$here"/check.sh "$out/"
cp "$here"/fixtures/*.fixture "$out/fixtures/"
