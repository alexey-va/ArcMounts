#!/usr/bin/env bash
set -euo pipefail

shopt -s nullglob
candidates=(build/libs/ArcMounts-*.jar)
production_jars=()
for candidate in "${candidates[@]}"; do
  [[ "$candidate" == *-plain.jar ]] || production_jars+=("$candidate")
done

[[ ${#production_jars[@]} -eq 1 ]] || {
  printf 'Expected exactly one production ArcMounts JAR, found %s\n' "${#production_jars[@]}" >&2
  exit 1
}

jar_path="${production_jars[0]}"
[[ -s "$jar_path" ]] || { printf 'Production JAR is empty: %s\n' "$jar_path" >&2; exit 1; }

entries="$(mktemp)"
descriptor="$(mktemp)"
trap 'rm -f "$entries" "$descriptor"' EXIT
jar tf "$jar_path" > "$entries"
grep -Fxq 'plugin.yml' "$entries"
grep -Fxq 'kotlin/collections/CollectionsKt.class' "$entries"
unzip -p "$jar_path" plugin.yml > "$descriptor"
grep -Fxq 'name: ArcMounts' "$descriptor"
version=$(sed -n 's/^pluginVersion=//p' gradle.properties)
[[ -n "$version" && "$jar_path" == "build/libs/ArcMounts-$version.jar" ]] || {
  printf 'Production JAR name does not match pluginVersion: %s\n' "$jar_path" >&2
  exit 1
}
declared_version=$(sed -n 's/^version:[[:space:]]*//p' "$descriptor")
[[ "$declared_version" == "$version" || "$declared_version" == "'$version'" || "$declared_version" == "\"$version\"" ]] || {
  printf 'plugin.yml does not declare version %s\n' "$version" >&2
  exit 1
}
grep -Fxq 'ru/arc/mounts/ArcMountsPlugin.class' "$entries" || {
  printf 'Production JAR is missing ru/arc/mounts/ArcMountsPlugin.class\n' >&2
  exit 1
}
grep -Fxq 'main: ru.arc.mounts.ArcMountsPlugin' "$descriptor"
grep -Fxq 'depend: [ARC]' "$descriptor"

if grep -Eq '^(ru/arc/mounts/api/|ru/arc/paper/api/|ru/arc/paper/sql/(PaperSqlServiceProvider|SharedPaperSqlService)[^/]*\.class$|ru/arc/paper/redis/(PaperRedisServiceProvider|SharedPaperRedisService)[^/]*\.class$|ru/arc/paper/metrics/PaperArcMetricsProvider[^/]*\.class$|ru/arc/paper/runtime/PaperNativeCleanupServiceProvider[^/]*\.class$|org/bukkit/|io/papermc/)' "$entries"; then
  printf 'Production JAR embeds an ARC-owned service/API or server-provided Paper class.\n' >&2
  exit 1
fi

printf 'Verified production JAR: %s\n' "$jar_path"
