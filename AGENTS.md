# AGENTS.md — operating manual for this repository

Backend service. **Java 25 LTS**, **Spring Boot 4.1.2**, Maven, PostgreSQL. Events go through a transactional outbox and an in-process partitioned bus;
there is no message broker (product owner decision 2026-11-07, design H-08).
Read this before anything else; `.github/copilot-instructions.md` holds the hard bans.

## Commands

```bash
./mvnw -B validate                                   # Checkstyle architecture gate
./mvnw -B test                                       # fast unit tests + ArchUnit (Surefire)
./mvnw -B verify                                     # the above + Testcontainers ITs (Failsafe)
./mvnw -B verify -DskipITs                           # skip ITs when Docker is unavailable
./mvnw -B test -Dtest=ArchitectureRulesTest          # architecture rules only
./mvnw -B test -Dtest=ResultTest                     # one test class
./mvnw -B spring-boot:run                            # run locally (needs Postgres; DATABASE_*, FLYWAY_* and identity env)
```

JDK 25 is required. Integration tests (`*IT.java`) need a running Docker daemon.

**Never report a build result you did not run.** Paste the terminal output. If you could not run
it, say so.

## Layout

```
kyc_aml/
├── AGENTS.md                          this file
├── pom.xml                            Boot 4 modular starters, no preview features
├── config/checkstyle/checkstyle.xml   statement-level gate (throw, imports, catch-all)
├── docs/
│   ├── specs/                         @business-analyst output
│   ├── adr/                           @architect output
│   └── workflow/                      @orchestrator state boards
├── requests/                          @qa-explorer HTTP Client files
├── openapi/                           API contract (OpenAPI specification)
├── scripts/check-write-lock.sh        phase boundary check
├── .github/
│   ├── copilot-instructions.md        always active: bans + router
│   ├── instructions/                  auto-injected by file path (applyTo)
│   ├── skills/                        loaded on demand
│   └── agents/                        eight roles, invoked with @name
└── src/
    ├── main/java/com/gs5/kycaml/
    │   ├── shared/kernel/             Result, ActorContext, ActorRole — keep tiny
    │   └── <module>/                  domain/ · adapters/
    └── test/java/com/gs5/kycaml/
        └── ArchitectureRulesTest.java structural gate
```

## Architecture in one paragraph

Each business module is self-contained: `domain/` is the write side in pure Java with a
package-private aggregate behind a `*UseCase`; `adapters/` holds web, persistence, messaging and
Spring wiring. Business failures are values — `Result<T, E>` with a `sealed interface *Error`
per operation — so the compiler forces every caller to handle exactly the failures that operation
can produce. There are no `*Service` classes and no `throw` statements in `src/main`.

## The eight agents

| # | Agent | Produces | May write | Gate |
|---|---|---|---|---|
| 0 | `@orchestrator` | state board | `docs/workflow/` | verifies every other gate |
| 1 | `@business-analyst` | specification | `docs/specs/` | no unresolved `ASSUMPTION` marker |
| 2 | `@architect` | technical design | `docs/adr/` | covers every command in the spec |
| 3 | `@test-designer` | contracts + failing tests | `src/test/`, stubs in `domain/` | `test-compile` passes, `test` **fails** |
| 4 | `@developer` | production code | `src/main/` | `verify` passes, `src/test/` untouched |
| 5 | `@qa-explorer` | exploratory findings | `requests/`, `src/test/` | `src/main/` untouched |
| 6 | `@code-reviewer` | review report | nothing | `[APPROVED]` |
| 7 | `@sec-reviewer` | security report | nothing | `[APPROVED]` |

Call each in a **fresh chat**. The separation is the point: an agent that can see the previous
agent's reasoning starts agreeing with it.

Stage 3 passing its build is a failure, not a success — green tests there assert nothing.

When a reviewer rejects, work goes back to **stage 3**, not stage 4: a failing test is written
for each defect before anything is fixed.

## Execution heuristics (macro roles vs micro subagents)

The eight roles above govern the **macro SDLC lifecycle**. Within any stage, agents must observe
these micro-level execution heuristics:

1. **Direct tools first:** Prefer direct tool calls (`read_file`, `edit_file`, targeted searches)
   for simple operations. Spawning a subagent introduces overhead and latency; do not delegate
   trivial tasks.
2. **Subagents for context isolation (`explore` / `research`):** Spawn an isolated background
   subagent only when an investigation spans many files or external sources and the raw output
   would pollute the conversation context. The subagent must return a synthesized summary.
3. **Deterministic tasks in isolation (`task`):** Run heavy build or verification cycles
   (`./mvnw verify`, Testcontainers) as discrete execution tasks. Return the pass/fail outcome and
   actionable failure output rather than dumping thousands of raw log lines into the conversation.
4. **Read-only review isolation (`code-review` / `security-review`):** Review stages focus
   strictly on git diffs, invariant adherence, and security attack surfaces (OWASP, BOLA, PII masking)
   with write tools permanently disabled.

## How the boundaries are actually enforced

Be honest about this, because the distinction matters:

- **`tools:` in each agent's frontmatter** removes the edit capability from the two reviewers
  entirely. That part is real.
- **Directory-level write locks are not enforceable from frontmatter.** No IDE restricts an
  agent's edits to `src/test/` versus `src/main/`. The prose in each agent file states the rule;
  **`scripts/check-write-lock.sh` and the CI workflow are what make it true.** Run the check after
  every stage rather than trusting a claim.
- GitHub lists custom agents and skills as **partially supported** in JetBrains IDEs, so behaviour
  there may differ from VS Code. Verify rather than assume.

```bash
./scripts/check-write-lock.sh green    # developer must not have touched src/test or docs
./scripts/check-write-lock.sh qa       # qa must not have touched src/main
./scripts/check-write-lock.sh red      # test-compile passes AND test fails
```

## Known state of this repository

- One business module exists: `risk` (customer risk scoring), specified from the ARGON analysis (an
  AML/KYC/CTF specification and architecture produced with Gemini and supplied by the product owner).
  `docs/workflow/customer-risk-scoring-state.md` records what each stage found. `ActorRole` carries
  the KYC roles. Callers are identified by JWT bearer tokens from Microsoft Entra ID (D-13 to D-16):
  `ISSUER_URI`, `TOKEN_AUDIENCE` and `JWK_SET_URI` are required, with no defaults; claim names are
  `app.identity.*`. No token, an invalid one, or claims that do not name exactly one role and one
  booking centre in scope: 401. Spring tests get test values from `src/test/resources/config/application.yml`.
- **NullAway runs on `src/main` at compile time** (Error Prone 2.52 + NullAway 0.14.3). It needs the
  `--add-exports` flags in `.mvn/jvm.config`, which `./mvnw` picks up automatically. If you build
  with another Maven (IntelliJ's bundled one included), point it at that file or the compile fails
  with an `IllegalAccessError`. Tests are not checked: they hand null to production code on purpose.
- **ArchUnit must stay at 1.5.1 or newer.** Version 1.4.0 cannot read Java 25 class files: it logs
  `Unsupported class file major version 69` at WARN, skips every class, and then reports all rules
  as passing. The suite was green while analysing nothing until this was caught. Treat a downgrade
  as a breaking change, and after any ArchUnit or JDK upgrade, break a rule on purpose once and
  confirm the build fails.
- `src/test/resources/archunit.properties` sets `archRule.failOnEmptyShould=true`, and there is no
  per-rule escape hatch left anywhere. Keep it that way: with it false, a typo in a package name
  turns a rule into a green test that checks nothing, and you will trust it.
- `openapi/customer-risk-scoring.yaml` is the API contract of the four `risk` endpoints, a **draft for
  the product owner's approval** (2026-11-27). `RiskApiContractIT` checks real responses against it
  (every operation and status, closed response schemas): a change to a route, a field, a status or a problem
  `type` changes the contract in the same commit, and that test stays green.
- **`mvnw` and `scripts/check-write-lock.sh` must stay executable** (git mode `100755`). Until
  2026-11-27 both were `100644`, so every CI run failed at `./mvnw: Permission denied` before Maven
  started: no build had ever passed in CI, only locally. Maven compiles with whatever JDK `JAVA_HOME`
  names; if that is not 25, the compile fails with `release version 25 not supported`.
- **Spring Boot 4 does not bind `server.error.*`** (removed in 4.0.0; use `spring.web.error.*`). A
  property under the old prefix is silently ignored, which is how `include-stacktrace: never` sat in
  `application.yml` doing nothing until 2026-11-08. Check a property against the Boot metadata before
  trusting it as a control.
- **`src/main/resources/sql-error-codes.xml` is empty on purpose and must stay.** Its presence makes
  Spring JDBC translate PostgreSQL errors by error code, so a lock timeout is transient and the outbox
  relay does not count it as a failed attempt. Deleting it breaks `OutboxTransientFailureIT`. When you
  test such a removal, delete the copy in `target/classes` too: `verify` without `clean` keeps it.
- **Never set DEBUG or TRACE on `org.springframework.security`.** It logs request paths, which carry
  customer numbers, and token validation detail (BR-43). `application.yml` pins it to INFO and
  `ProductionIdentitySettingsTest` fails if that line goes.
- An identity setting that is present but empty stops startup (`IdentitySettings`). Left to Spring Boot, an
  empty issuer or audience silently drops that check. Entra: the audience is the app's client id GUID, and
  the app registration needs `accessTokenAcceptedVersion: 2`.
- **Never enable `spring.mvc.log-request-details`** together with DEBUG on `org.springframework.web`:
  `DispatcherServlet` would then read and log form bodies before the caller is identified (BR-01, BR-43).
- **Deployment controls for D-11 (not enforced in code):** `FLYWAY_USERNAME` must differ from
  `DATABASE_USERNAME`; the service role must not be a superuser or a member of the schema owner; no
  `pg_service.conf` `user=`, `options=-c role=` or pool init `SET ROLE` for the service connection; and
  `spring.flyway.locations`, `callback-locations`, `init-sqls`, `jdbc-properties` stay unset. Whoever
  controls `spring.flyway.*` holds the schema owner's power anyway (exhaustive review, 2026-11-09).
- **Onboarding reaches this service only from the internal network (D-17).** Nothing from the internet may
  route to it. This is a deployment control, and it is what accepts the key-fetch risk (F1) for onboarding.
  Customer-facing callers go through the BFF (ADR, decision 2026-11-11).
- Migrations run as the schema owner (`FLYWAY_USERNAME`), the service as a role that owns nothing
  (`DATABASE_USERNAME`); `V5` grants it its rights through the Flyway placeholder `service_role`.
