# Saffron for JetBrains IDEs

The IntelliJ Platform plugin for Saffron, the `saffron-ai` test runner
(https://www.npmjs.com/package/saffron-ai). It runs the runner's CLI and
its language server and shows the results in the Saffron tool window, run
configurations and the editor.

## Layout and commands

- `src/main/kotlin/ai/saffron/jetbrains/`: the plugin (`run/`, `ui/`, ...)
- `src/test/kotlin/`: tests

```bash
./gradlew test --offline -q
./gradlew buildPlugin        # build/distributions/*.zip
./gradlew runIde             # a sandbox IDE with the plugin
```

Drop `--offline` on a first build, before Gradle has its dependencies
cached. If Gradle reports a test that no longer exists, delete
`build/instrumented` and `build/test-results` and run again.

## Rules

- This repository is public. A comment says what the code does now and why.
  Keep commit messages short and plain.
- The plugin mirrors the runner. For anything the runner decides (the test
  folder and which files it runs, project paths, `{data:...}` references,
  `As "..."` sessions, the JSON its commands print), match the runner's
  behavior rather than re-deriving the rule.
- Keep disk and process work off the UI thread.
- Every fix comes with a test, and every user-visible change with an entry
  under *Unreleased* at the top of `CHANGELOG.html`. The Marketplace shows
  that file as it is.
- An entry says what changed for the user and what to do, never how it
  works inside: at most 9 bullets a release and 25 words a bullet, under
  *After you update*, *New*, *Improved* and *Fixed*.
- User-facing text is short and uses plain punctuation, without em dashes.
  It never leaves out a limit, a cost, a security advice or a way to lose
  data.
- The code is public to read under the Saffron Free Use License
  (`LICENSE`).
