#!/usr/bin/env bash
set -euo pipefail
here=$(cd -- "$(dirname -- "$0")" && pwd)
if [[ -f "$here/RuleFormat.kt" ]]; then
  source_dir=$here
else
  source_dir=$here/../../app/src/main/java/com/taplus/enhance/copydirect
fi
: "${GRADLE_HOME:?set to Gradle 9.9.1 installation (bundled Kotlin compiler)}"
: "${ANDROID_ALL_JAR:?set to android-all-4.4_r1-robolectric-r2.jar}"
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
lib=$GRADLE_HOME/lib
java=${JAVA_HOME:+$JAVA_HOME/bin/}java
"$java" -cp "$lib/*" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect \
  -classpath "$ANDROID_ALL_JAR:$lib/kotlin-stdlib-2.4.21.jar" -d "$work/check.jar" \
  "$source_dir/RuleFormat.kt" "$source_dir/RuleTemplate.kt" "$source_dir/WebUrlWords.kt" "$here/CheckRules.kt"
"$java" -cp "$work/check.jar:$ANDROID_ALL_JAR:$lib/kotlin-stdlib-2.4.21.jar" \
  com.taplus.enhance.copydirect.CheckRulesKt "$1" "$2" "$here/fixtures"
