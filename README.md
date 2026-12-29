# Saffron for JetBrains IDEs

[![Build](https://github.com/s-chathuranga-j/saffron-jetbrains-plugin/actions/workflows/build.yml/badge.svg)](https://github.com/s-chathuranga-j/saffron-jetbrains-plugin/actions/workflows/build.yml)

Write, run and review [Saffron](https://saffron-ai.io) tests in IntelliJ IDEA, WebStorm, PyCharm, Rider and other JetBrains IDEs, version 2024.2 or later, Community editions included.

Saffron tests are end-to-end tests written in plain language. An AI agent records each test once, and every later run replays the recording with no AI and no tokens.

## What you get

- **Colours** for `.saffron` files, with no setup.
- **Completion, checks as you type, go to definition and hover** in `.saffron` and `.feature` files. Needs LSP4IJ.
- **Help in the settings files**, with no setup: names and values as you type, what each setting does, and marks for mistakes. In `saffron.config.json`, and in `saffron.extensions.json`, which names your [helpers and plugins](https://saffron-ai.io/docs/helpers). It comes from the saffron-ai in your project, so it fits your version. Versions up to 1.8.4 bring none.
- **Run scenario**, **Replay only** and **Headed** above each scenario. On a Scenario Outline they run every row. Needs LSP4IJ.
- **Right-click, Run** on a feature file, on a folder, or inside a scenario to run only that one.
- **Run configurations** for `saffron run`, `report`, `trace`, `accept` and other commands, to save and share.
- **Choose the environment** your runs use, if your project has [named environments](https://saffron-ai.io/docs/environments). It needs saffron-ai 1.8.7 or later.

The Saffron tool window is on the right:

| Tab | What you do there |
|---|---|
| Files | Run ticked files or all of them, on iOS or Android too (preview) |
| Last Run | Follow a run live. Then open a failed step's picture, video, crash report or replay, and see what accessibility checks found (beta) |
| Proposals | Read what each recording or heal changes, then accept or reject it. Open a draft pull request, or write Playwright specs (beta) |
| CI Runs | See what your branch's runs on GitHub Actions or Azure Pipelines (experimental) found, and import their heals |
| Tags | Tick tags and run them |
| Health | See steps with several recordings, steps that say the same, and your settings |
| Orphans | Delete recordings that no scenario uses |
| Dashboard | See passing, failing, flaky and slow scenarios |

For videos and replays, put this in `saffron.config.json`:

```json
{ "results": { "video": "retain-on-failure", "trace": "retain-on-failure" } }
```

saffron-ai 1.8.4 and older ignore `"results"`. With them, write `"video"` and `"trace"` at the top of the file.

## Set it up

1. In **Settings, Plugins, Marketplace**, install **Saffron** and the free [LSP4IJ](https://plugins.jetbrains.com/plugin/23257-lsp4ij).
2. In your project, run `npm i -D saffron-ai`. The plugin needs version 1.7.1 or later: with an older one, some parts are missing. Saffron needs Node.js 22.12 or later.
3. Open a `.saffron` file. New to Saffron? Start with [your first run](https://saffron-ai.io/docs/first-run).

Always install `saffron-ai` in the project. Without it, the plugin downloads it through `npx`. In a terminal, a bare `npx saffron` then fetches another npm package that has nothing to do with Saffron.

## Good to know

- **A run can cost AI usage.** It records what is new and heals what broke, on your own AI account. **Replay only** uses no AI.
- **Runs are real.** They use your app and its data, run your `setup` and `teardown` commands, and start the programs that `saffron.extensions.json` names.
- **By default a `Then` step is never healed.** The one exception is the query of a database check, after a schema change. [How recordings are checked](https://saffron-ai.io/docs/how-recordings-are-checked)
- **Accept All leaves out proposals that need a closer look.** The rest it accepts, read or not. An `accept` run configuration that names no file does the same, and a `reject` one deletes every proposal.
- **Remove All in Orphans deletes files.** A recording you delete by mistake must be recorded again, unless Git has it.
- **Only Import Run changes your project from CI.** You sign in with `gh` or `az`, and the plugin never sees your sign-in. It asks before a download of more than 100 MB (**Settings, Tools, Saffron**).
- **Accessibility checks find only some problems.** A clean run does not mean that a page is accessible.
- **Saffron starts only in a project you trust.**

More: [Editors](https://saffron-ai.io/docs/editors), [CI runs in your IDE](https://saffron-ai.io/docs/ci-runs-in-your-ide) and the [changelog](https://saffron-ai.io/docs/changelog).

## Build it

```bash
./gradlew buildPlugin        # build/distributions/saffron-jetbrains-<version>.zip
./gradlew runIde             # an IDE with the plugin, to try it
./gradlew test
```

## Questions and bug reports

https://github.com/s-chathuranga-j/saffron-community/issues, for all of Saffron.

## License

[Saffron Free Use License 1.2](LICENSE), also at https://saffron-ai.io/docs/license. This plugin's source is public to read, and the license still applies to it. The source of `saffron-ai` is closed.
