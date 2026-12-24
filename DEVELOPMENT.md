# Development

Read this file, [ARCHITECTURE.md](ARCHITECTURE.md) and [TODO.md](TODO.md) before starting work.

## Requirements

- JDK 21 or newer. Bytecode targets Java 21.
- Maven is not required; use the wrapper.

## Commands

Run from `backend/`. On Windows PowerShell use `.\mvnw.cmd` instead of `./mvnw`.

```bash
./mvnw test              # tests
./mvnw verify            # tests and executable jar
./mvnw spring-boot:run   # start on http://127.0.0.1:8080
```

Check that it is running:

```bash
curl http://127.0.0.1:8080/actuator/health
```

## Workflow

1. Take one task from `TODO.md` and create a branch for it from `main`.
2. Write a failing test, make it pass, then clean up.
3. Run `./mvnw verify`.
4. Commit one logical change with a short message. Documentation that records a decision goes with the work.
5. Tick the task in `TODO.md`.
6. Open a pull request and merge it once CI is green. Do not squash; the small commits are kept.

Nothing is pushed without the owner's approval.

## Conventions

- Business rules do not depend on Spring, SQL or Docker.
- Prefer records and immutable objects.
- Add a dependency only in the task that uses it.
- No secrets in the repository, including test fixtures.
- Do not describe planned behaviour as if it exists.

## Log

### Milestone 0
- **0.1** Backend skeleton on Spring Boot 4.2. The server binds to loopback because there is no authentication
  yet, and only the `health` actuator endpoint is exposed. Tests cover both. A design review before the first
  domain code added recovery runs, rules for denial, faults and cancellation, crash-safe approvals, and the rule
  that a workspace is untrusted once a build has run in it.
- **0.2** GitHub Actions runs `./mvnw verify` on JDK 21 for pull requests and `main`. The workflow token is
  read-only, because a pull request can contain any code.

### Milestone 1
- **1.1** `Run` is an immutable record holding the state machine, with no Spring or database code. Writing it showed
  that a cancelled deployment must remember the cancellation while it rolls back, hence `cancel_requested`.
