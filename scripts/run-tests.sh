#!/usr/bin/env bash
# Runs the Maven test suite, working around a Termux/Android-only problem: the sqlite-jdbc
# dependency bundles a Linux/aarch64 native library built against glibc, which fails to load
# under Android's bionic libc (UnsatisfiedLinkError / NativeLibraryNotFoundException) - any
# test touching App.connection or a Matter/sensor SQLite table needs this to pass.
#
# Fix: extract the jar's own Linux-Android/<arch> variant once into a project-local,
# gitignored cache (.sqlite-native/, untouched by "mvn clean"), and point sqlite-jdbc at it.
# On a non-Termux machine this is a no-op; the bundled Linux/<arch> library just works.
#
# Usage: scripts/run-tests.sh [extra mvn args, e.g. -Dtest=MatterUtilsTest]
set -euo pipefail
cd "$(dirname "$0")/.."

MVN_ARGS=("$@")

if [ -d /data/data/com.termux ]; then
	NATIVE_DIR="$(pwd)/.sqlite-native"
	NATIVE_LIB="$NATIVE_DIR/libsqlitejdbc.so"
	ARCH=$(uname -m)

	if [ ! -f "$NATIVE_LIB" ]; then
		JAR=$(find "$HOME/.m2/repository/org/xerial/sqlite-jdbc" -name "sqlite-jdbc-*.jar" 2>/dev/null | sort -V | tail -1)
		if [ -z "$JAR" ]; then
			echo "sqlite-jdbc jar not found under ~/.m2 - run 'mvn -o compile' once first to resolve dependencies." >&2
			exit 1
		fi

		mkdir -p "$NATIVE_DIR"
		unzip -p "$JAR" "org/sqlite/native/Linux-Android/$ARCH/libsqlitejdbc.so" >"$NATIVE_LIB"
		echo "Extracted sqlite-jdbc's Linux-Android/$ARCH native library to $NATIVE_LIB"
	fi

	MVN_ARGS+=("-DargLine=-Dorg.sqlite.lib.path=$NATIVE_DIR -Dorg.sqlite.lib.name=libsqlitejdbc.so")
fi

set +e
mvn -o test "${MVN_ARGS[@]}"
STATUS=$?
set -e

echo
echo "== Summary =="
grep -h "Tests run" target/surefire-reports/*.txt 2>/dev/null || echo "(no surefire reports found)"

exit $STATUS
