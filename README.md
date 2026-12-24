# FORGE

[![CI](https://github.com/kamilsft/multi-agent-devops/actions/workflows/ci.yml/badge.svg)](https://github.com/kamilsft/multi-agent-devops/actions/workflows/ci.yml)

A multi-agent system that takes a GitHub repository and builds, tests, repairs and deploys it.

> **Status: early development.** Only the backend skeleton exists. The pipeline described below is the design
> being implemented; [TODO.md](TODO.md) shows what is done.

## Idea

```text
repository URL -> analyse -> build -> test -> package -> deploy -> verify
                               ^        |                             |
                               +-repair-+                          roll back
```

- **Deterministic where possible.** Detection, builds, tests and deployment are ordinary code. A local LLM is
  used to diagnose failures and propose fixes.
- **Guarded actions.** Agents cannot run anything directly. Each action passes an Execution Gateway that answers
  ALLOW, DENY or REVIEW and records the decision.
- **Isolated execution.** Repository code never runs on the host: builds use restricted, disposable containers, and
  deployed applications run in restricted containers too.
- **Local and free to run.** Docker for deployment, Ollama for inference. No paid APIs.

The first supported targets will be Spring Boot and FastAPI applications.

## Run the backend

Requires JDK 21 or newer.

```bash
cd backend
./mvnw spring-boot:run

# in a second terminal
curl http://127.0.0.1:8080/actuator/health
```

On Windows PowerShell, use `.\mvnw.cmd`.

## Documentation

- [ARCHITECTURE.md](ARCHITECTURE.md): design, security model, data model, API, decisions
- [DEVELOPMENT.md](DEVELOPMENT.md): setup, workflow, conventions
- [TODO.md](TODO.md): roadmap and progress
