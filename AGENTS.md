# AGENTS.md

James Ward's MCP server ([jamesward/mcp](https://github.com/jamesward/mcp)) at `https://mcp.jamesward.com/`: a ZIO HTTP server, using [zio-http-mcp](https://github.com/jamesward/zio-http-mcp), built as a GraalVM native binary. For now it serves one feature, Skills, to every repo of [the factory](https://github.com/jamesward/projects) (its DESIGN.md 16). `GET /health` answers 200 with `{"status":"ok","skills":<count>,"commit":"<sha>","rejected":null}`; heroku-ops probes it, and `factory-sync.py` reads `commit`, the jamesward/skills commit being served. `rejected` is `main`'s newest commit when that one can't be served.

- **Skills:** `LiveSkills` serves `skills/` from the `main` branch of [jamesward/skills](https://github.com/jamesward/skills), read with [zio-git](https://github.com/jamesward/zio-git) (`SkillsSource`), as `skill://jamesward/skills/<name>/SKILL.md`. It lists the repository's refs every minute (about 8 KB) and reads the files only when `main` moved, so a merge is live within about a minute. It keeps the skills it has when GitHub fails, or when a commit can't be served: a skill with invalid frontmatter or over the size limits, or no skills. At startup it falls back from such a commit to the latest `skills-X.Y.Z` release; it doesn't start if GitHub can't be reached after a few tries.
- **Stateless MCP:** requests need no `initialize` or session (`statelessRoutes`), so restarts don't break clients, and `curl` can read a skill. Clients aren't notified when the skills change; they get the new ones with their next request.
- **`CheckSkills`:** `./sbta "Test/runMain CheckSkills <skills directory>"` fails if the server couldn't serve those skills. jamesward/skills' CI runs it from this repo's `main`, so keep its name and argument.

## Skills

Follow the `zen-of-projects` Skill.

- For Scala 3 and ZIO code (writing or reviewing it), follow `zen-of-scala`.
- For design, domain modeling, effects and testing strategy, follow `zen-of-james`.

Get them with `./sbta extractSkillsJars` (into `.kiro/skills/`), and read the relevant ones before working.

## MCP

The MCP server is `sbta` (`./sbta --mcp`), configured in `.kiro/settings/mcp.json` and `.mcp.json` (enabled in `.claude/settings.json`). In Claude Code its tools are deferred: load them with ToolSearch.

## Build, Test & Dev Workflow

- Use the MCP server `sbta` (this build's `./sbta --mcp`) for all sbt work: build, test and run
  with `compile`, `test` (`tests` for specific classes, `full` for all), `run`, `clean` and
  `publish-local`; inspect the build with `projects`, `test-names`, `main-classes`, `dependencies` and
  `show`. Use `sbt-task` for any other command (e.g. `reload`) and `list-tasks` to find tasks. Don't run
  `sbt` or `./sbta` in a shell while the MCP tools are available; if the server is unavailable, say so and
  fall back to `./sbta <command>`.
- After editing Scala 3 sources, check them with `check` (pass the edited files: a fast type check
  without compiling; `"scope":"module"` after changing an API), then run `compile` and `test` before
  declaring the work done.
- For Scala symbols use `glob-search` (find or list), `inspect` (members and signatures) and
  `symbol-location` (source location) rather than text search or guessing APIs. JavaDoc/ScalaDoc
  lookups are the proxied javadocs.dev tools of the same server.

Full validation (CI runs the same):

```bash
./sbta "Test / compile; testFull; nativeImage"
```

- Dev server: `./sbta dev` (`~Test/runReload`, `AppTest`: text logs) on `http://localhost:8080/`. `PORT` overrides the port. Like production, it reads the skills from GitHub.
- Tests: `McpJamesWardGuardSpec` covers the guard (stub routes behind a built guard, and the real routes on a server, with `X-Forwarded-For`). `McpJamesWardSpec` serves the fixture skills in `src/test/resources/skills/` (and the unservable one in `src/test/resources/broken-skills/`) through `FakeSkillsSource`, an in-memory jamesward/skills whose `main` the tests move; `LiveSkillsSpec` uses it to cover polling and the fallbacks. `SkillsSourceGitHubSpec` reads github.com/jamesward/skills, so it needs network access. No tests need Docker or paid services.
- Native image: `nativeImage` builds the server as a GraalVM native binary at
  `target/out/jvm/scala-3.10.1/mcp-jamesward/native-image/mcp-jamesward` (about 3 minutes, 3 GB of memory).
  sbt-native-image downloads GraalVM Community into `~/.cache/coursier/jvm/`; its version is
  `nativeImageVersion` in `build.sbt` plus the download URLs in `project/graalvm-jvm-index.json`
  (update both together: the plugin's Coursier 2.0.3 can't read the current Coursier JVM index).
  Linking needs `gcc` and zlib (`libz`). A machine whose linker can't find zlib (NixOS) adds
  `-H:NativeLinkerOption=-L<zlib lib dir>` to `nativeImageOptions` in a gitignored `local.sbt`. A library
  that initializes classes at build time can fail the build with "object of type ... was found in the
  image heap"; add the named classes to `--initialize-at-build-time` in `build.sbt` after checking they
  hold no startup state.

## Production

- Heroku app `mcp-jamesward` serving `mcp.jamesward.com`. Buildpacks, in order: `heroku/jvm` (the JDK for sbt during the build), `https://github.com/jamesward/buildpack-scala`, whose native image mode runs `nativeImage` and ships only the binary, at `bin/mcp-jamesward`.
- `Procfile`: `web: bin/mcp-jamesward -XX:+ExitOnOutOfMemoryError -Djava.net.preferIPv4Stack=true`. A native binary ignores `JAVA_TOOL_OPTIONS`, so the JVM defaults buildpack-scala sets for JVM apps are passed as arguments here. The max heap defaults to 80% of the dyno's memory limit.
- Logs JSON, one object per line, with `request_id` from `X-Request-ID`, through zio-logging's `consoleJsonLogger` and the SLF4J bridge (`AppLogging`). A request's defect is logged once at ERROR, with its cause, `request_id` and `client_ip` (`AppLogging.logDefects`, innermost). Failures of the skills poll are WARN when they pass by themselves (GitHub down, a timeout) and ERROR otherwise (`SkillsError.logLevel`, or a defect); at one poll a minute, ERRORs stay under heroku-ops' threshold of 10 in 5 minutes, and `/health`'s `rejected` is the other sign.
- Guard: zio-http-guard (`McpJamesWardGuard`) is outermost on every route, MCP included, with the request logger inside it (its lines carry `client_ip`, `guard_tier`, `guard_reason`) and `AppLogging.requestId` outside it (so `guard_blocked` lines carry `request_id` too). Detectors: `probe` (`Probe.suspectPath`, judged without `.well-known` segments so MCP OAuth discovery under an endpoint isn't flagged; a `404` that flags the client for `GUARD_FLAG_FOR`) and `client-hints`. No route is budgeted (`NewKeyPerClient`): every request is answered from the skills in memory (a background fiber fetches them), with no outbound fetch, parsing of third-party content, model call or storage; add a budget with its own config prefix if a route or MCP tool starts doing such work. `GET /health` is never judged and passes even for a flagged client. zio-http-guard (0.4.1+) adds a `404` route for every path the guarded routes don't serve, so probes of unrouted paths are judged too. Thresholds, actions and the mode are zio-http-guard's `GUARD_*` config vars (none set on Heroku; defaults apply). Tests: `McpJamesWardGuardSpec`.
- Runtime metrics (`log-runtime-metrics`): on.
- Watched by heroku-ops (FACTORY.md "Watched Heroku apps"): log drain, webhook and a probe of `/health`.

## Hostile input

Adversarial review 2026-12 (read of `src/main`, no code change). What the next change must keep:

- Every request is answered from the skills in memory. The only outbound fetch is `LiveSkills`' poll of github.com/jamesward/skills (a fixed URL, 45-second timeout, never built from a request), so no request can trigger fetching, parsing of third-party content, a model call or storage. A route or MCP tool that does any of those needs a guard budget.
- The skills' source is the owner's repository: content is read whole into memory, but `McpSkillsJars` limits (frontmatter, size) reject a commit that can't be served, and the previous skills stay live.
- `Probe.suspectPath` ignores `.well-known` segments only so OAuth discovery works; `/health` is the only path exempt from the detectors.
- Open (not verified, no fix): the request body cap is zio-http's server default (`Server.default`); set it explicitly if a route starts accepting larger bodies.

## Maintenance routine

`.factory/MAINTENANCE.md`.

## Exceptions

- No sbt-native-packager: production runs the GraalVM native binary (sbt-native-image), so there's no `JavaAppPackaging` or `stage`.
