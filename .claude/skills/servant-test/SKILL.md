---
name: servant-test
description: Build and run Servant's test suite (Maven/JUnit), including the Termux/Android sqlite-jdbc native-library workaround this sandbox needs. Use whenever asked to run, fix, or check tests in this repo, or before committing a change here.
---

# Running Servant's tests

Always run tests through `scripts/run-tests.sh`, not a bare `mvn test`:

```bash
bash scripts/run-tests.sh                      # full suite
bash scripts/run-tests.sh -Dtest=MatterUtilsTest   # a single test class
```

(Invoke it with `bash`, not `./scripts/run-tests.sh` - this sandbox's `/usr/bin/env` lives
elsewhere, so the shebang alone won't execute.)

## Why this script exists

On a normal Linux machine `mvn test` just works. On this Termux/Android sandbox it doesn't:
sqlite-jdbc bundles a Linux/aarch64 native library built against glibc, and Android's bionic
libc can't load it - any test touching `App.connection` (most of `matter`, `sensors`,
`productivity`) fails with `UnsatisfiedLinkError` or `NativeLibraryNotFoundException`, usually
doubling the failure count (once in `@Before`, once more in `@After`'s `connection.close()`
NPE) in a way that's easy to misread as a real test regression.

The script extracts the *same jar's* `Linux-Android/<arch>` native library variant into a
project-local, gitignored cache (`.sqlite-native/`, untouched by `mvn clean`) once, and points
sqlite-jdbc at it via `-DargLine`. On any other machine (the Pi, CI, a real Linux dev box) the
script is a no-op passthrough to `mvn test` - the bundled library just works there.

## After it runs

The script always prints a `== Summary ==` block at the end with one `Tests run: ...` line per
test class, scraped from `target/surefire-reports/*.txt`, even on failure. Read that first; for
a failing class, open its `target/surefire-reports/<FQCN>.txt` for the actual stack trace.

## Established workflow in this project

Compile main sources first with `mvn -q -o compile` while iterating (fast signal), run the full
test script before telling the user something is done, and never `git commit`/`git push` here
without the user explicitly asking for it in that turn - confirm with something like "¿Comiteo
y pusheo?" even after a green test run.
