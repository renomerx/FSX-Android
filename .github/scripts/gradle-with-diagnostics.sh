#!/usr/bin/env bash
# Run a Gradle task while surfacing concise diagnostics as GitHub check annotations.
set -uo pipefail

log_file="${RUNNER_TEMP:-${TMPDIR:-/tmp}}/gradle-diagnostics-${GITHUB_JOB:-job}.log"
set +e
./gradlew "$@" --no-daemon --stacktrace --console=plain 2>&1 | tee "$log_file"
gradle_status=${PIPESTATUS[0]}
set -e

if [[ "$gradle_status" -ne 0 ]]; then
    mapfile -t diagnostic_lines < <(
        grep -Ei '(^e: |(^|[[:space:]])error:|^> Task .* FAILED|^\* What went wrong:|^Execution failed for task|^Caused by:|^FAILURE: Build failed|^> There were failing tests|^Could not (resolve|find)|^No matching variant of)' "$log_file" | tail -n 40
    )
    if ((${#diagnostic_lines[@]} == 0)); then
        mapfile -t diagnostic_lines < <(tail -n 35 "$log_file")
    fi
    for line in "${diagnostic_lines[@]}"; do
        line="${line//'%'/'%25'}"
        line="${line//$'\r'/'%0D'}"
        line="${line//$'\n'/'%0A'}"
        printf '::error title=Gradle diagnostic::%s\n' "$line"
    done
fi

exit "$gradle_status"
