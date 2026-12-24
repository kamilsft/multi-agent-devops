# FORGE architecture

FORGE takes a GitHub repository URL and carries the application through analysis, build, test, repair,
packaging and local deployment. This document describes the target design. **What exists today is listed in
[TODO.md](TODO.md)**; anything not ticked there is a plan, not a feature.

## 1. Principles

1. **Deterministic first.** An LLM is used only where the input is open-ended, which in practice means
   diagnosing failures and proposing fixes. Detecting a `pom.xml` is an `if`, not a prompt.
2. **The model proposes, code disposes.** LLM output is untrusted data. It is parsed against a schema and
   becomes an action request. It never becomes a shell command directly.
3. **One door for side effects.** Every protected action goes through the Execution Gateway.
4. **State lives in PostgreSQL.** A killed process must be able to resume its runs.
5. **Infrastructure is added when a requirement needs it**, not because it is on the list.

## 2. System overview

```mermaid
flowchart LR
    UI[React UI] -->|REST / WebSocket| API
    subgraph CP[Control plane: Java, Spring Boot]
        API[API] --> ORC[Orchestrator<br/>state machine]
        ORC --> AG[Agents]
        AG --> GW[Execution Gateway]
        GW --> PDP{Policy decision}
        GW --> TR[Tool registry]
    end
    PDP -.later.-> AEGIS[AEGIS]
    ORC <--> DB[(PostgreSQL)]
    GW -->|audit| DB
    TR --> SB[Docker sandbox]
    TR --> DEP[Local Docker deployment]
    AG <-->|RabbitMQ| PY[Python reasoning worker]
    PY --> OL[Ollama]
```

There are two processes of our own:

| Process | Owns | Must never have |
|---|---|---|
| Control plane (Java) | run state, policy, tools, API, Docker access | unvalidated model output |
| Reasoning worker (Python) | prompts, log reduction, Ollama calls, evals | Docker access, secrets, database access |

The split is a security boundary. The process that reads attacker-controlled text and talks to a model has no
ability to act on the result.

## 3. Agents

An agent is a component with one responsibility, a typed input and output, and an explicit list of tools it
may request. Most of them contain no LLM.

| Agent | Responsibility | LLM |
|---|---|---|
| Orchestrator | choose the next step, enforce limits, persist state | no |
| Repository | clone, detect framework, build tool and runtime version | no |
| Build | run the build in the sandbox, collect artifacts | no |
| Testing | run tests, parse reports into structured results | no |
| Debugging | classify a failure, propose a patch | **yes** |
| Security | run dependency, image and secret scanners, apply thresholds | no |
| Docker | render a Dockerfile from a template, build the image | no |
| Deployment | start the container, record the release | no |
| Monitoring | health checks and metrics after deployment | no |
| Recovery | roll back to the last healthy release | no |

### How agents interact

Agents do not call each other. Each one returns a result to the orchestrator, which persists it and picks the
next step. Later agents read earlier results from the run context.

- With ten agents, direct calls would allow up to 90 directed links to reason about. A hub needs ten.
- The orchestrator is the only place where retry limits, cancellation and approval are enforced.
- The cost is a central component. It is acceptable because its state is in the database, not in memory.

Adapting the plan means choosing among **allowed transitions** based on results: skip tests when there are
none, enter repair when a build breaks, roll back when health checks fail. The model cannot invent a step.

## 4. Run state machine

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> ANALYZING
    PENDING --> ROLLING_BACK: recovery run
    ANALYZING --> BUILDING
    ANALYZING --> FAILED: unsupported project
    BUILDING --> TESTING
    BUILDING --> REPAIRING: build failed
    TESTING --> SCANNING
    TESTING --> REPAIRING: tests failed
    REPAIRING --> BUILDING: patch applied
    REPAIRING --> FAILED: no usable patch
    BUILDING --> FAILED: repair attempts exhausted
    TESTING --> FAILED: repair attempts exhausted
    SCANNING --> PACKAGING
    SCANNING --> FAILED: threshold exceeded
    PACKAGING --> DEPLOYING
    PACKAGING --> FAILED
    DEPLOYING --> VERIFYING
    DEPLOYING --> ROLLING_BACK: start failed
    VERIFYING --> SUCCEEDED
    VERIFYING --> ROLLING_BACK: unhealthy
    ROLLING_BACK --> ROLLED_BACK
    ROLLING_BACK --> FAILED: no healthy release
```

Three rules apply to every active state and are left out of the diagram:

- **Approval.** When the gateway answers REVIEW, the run moves to `WAITING_APPROVAL` and remembers the state it
  came from. Approval returns it there. Rejection and expiry are treated as DENY.
- **Denial and infrastructure faults.** DENY, or a transient fault whose retries are exhausted, fails the run.
  It never leads to `REPAIRING`: an unavailable Docker daemon is not something a model can fix. From `DEPLOYING`
  or `VERIFYING` the run goes to `ROLLING_BACK` instead, which does nothing if the old release is still running.
- **Cancellation.** The current container is stopped and the run ends in `CANCELLED`. Once deployment has started,
  cancelling goes through `ROLLING_BACK` first. Cancelling during `ROLLING_BACK` is refused.

Callers never set a status. They report an event (step completed, failed, cancelled) and `Run` derives the next
status, so an illegal jump cannot be expressed.

A project without tests passes `TESTING` with the result `NO_TESTS`. `SCANNING` arrives after the MVP; until then
the transition is `TESTING -> PACKAGING`.

A run ends once the deployment is verified. A deployment then has its own lifecycle, watched by the Monitoring
agent. If it becomes unhealthy later, or a user asks for a rollback, a run of kind `RECOVERY` starts. It skips the
pipeline and goes straight to `ROLLING_BACK`.

**Rollback.** The target is the newest earlier deployment that passed verification, not simply the previous one.
Only one run per project and environment may be between `DEPLOYING` and its end; the database enforces this, so two
runs cannot roll back over each other. Returning to an image digest already approved for that environment does not
need a second approval, because waiting for a person would prolong an outage.

**Retry and repair are different things.** A retry repeats the same work after a transient fault such as a
network timeout, with backoff. A repair changes the input because the failure is deterministic. Retrying a
compilation error only wastes time.

## 5. Execution Gateway

```mermaid
sequenceDiagram
    participant A as Agent
    participant G as Gateway
    participant P as Policy
    participant D as Database
    participant T as Tool
    A->>G: ActionRequest(tool, args)
    G->>G: tool registered, allowed for agent, args valid
    G->>P: decide(request)
    P-->>G: ALLOW, DENY or REVIEW
    G->>D: record request and decision
    alt ALLOW
        G->>D: commit status EXECUTING
        G->>T: execute
        T-->>G: result
        G->>D: record outcome
        G-->>A: result
    else DENY
        G-->>A: denied, with reason
    else REVIEW
        G-->>A: pending approval
    end
```

| Decision | Example actions |
|---|---|
| ALLOW | clone from github.com, build or test inside the sandbox, read logs |
| REVIEW | apply a patch that touches tests or build files, deploy to production |
| DENY | unknown tool, tool outside the agent's list, host path outside the workspace |

**Fail closed.** If the policy cannot be evaluated, the answer is DENY.

**Approval without blocking a thread.** On REVIEW the step ends and the run is parked. After approval the step
runs again from the start, and the gateway finds the matching approval. The details matter:

- An approval is bound to a SHA-256 fingerprint of run, step id, tool and canonical arguments. Arguments carry
  content hashes (patch SHA-256, image digest), so changed content needs a new approval.
- Resuming reuses the same `run_steps` row. `attempt` grows only for a retry or a new repair cycle. Otherwise the
  fingerprint would change and the run would ask for approval forever.
- An approval expires and is used once. Consuming it and marking the action `EXECUTING` is one transaction. After a
  crash the same action may continue under its consumed approval.
- A model may answer differently the second time, so a proposed patch is stored *before* approval is requested,
  and the stored patch is what gets applied.

**Crash safety.** Steps can run twice, so tools must cope with it:

- An action is committed as `EXECUTING` before the tool runs. A process that dies leaves a visible trace.
- Containers and images get names and labels derived from the action id. A resumed tool looks for the existing one
  before creating another.
- Before a patch is re-applied, the workspace is restored from the commit plus the patches already accepted.
- A worker renews its lease during long steps, and the gateway checks lease ownership just before executing. This
  narrows the window for a stale worker; deterministic names cover what is left.

**AEGIS.** The gateway depends on one interface, `PolicyDecisionPoint`. The MVP ships a local rule-based
implementation. An AEGIS adapter will be a second one. Local rules always apply and the stricter answer
wins, so AEGIS can tighten the policy but cannot open a hole in it. The adapter is not designed further until
the AEGIS API is available.

## 6. Security model

Building a repository means running a stranger's code. A Maven plugin or a `setup.py` can do anything the
process can do.

| Threat | Mitigation |
|---|---|
| Malicious build script | throwaway container: non-root, all capabilities dropped, `no-new-privileges`, CPU, memory, PID and time limits, only the workspace mounted, never the Docker socket |
| Build code tampers with the workspace (`.git/config`, hooks, symlinks to host files) | after the first sandbox run the workspace is hostile: `.git` stays outside the mount, the control plane never runs git on sandbox-written metadata, and file access rejects symlinks and real paths outside the workspace |
| Repository ships a hostile Dockerfile | ignored; FORGE renders its own. Templates have no `RUN` step that executes repository or dependency code; Python dependencies are installed in the sandbox and copied in |
| The deployed application is hostile | non-root, capabilities dropped, `no-new-privileges`, resource limits, no host mounts, port published on 127.0.0.1 only |
| Build code calls the FORGE API to approve itself | API token required before the sandbox exists; sandbox never receives it |
| SSRF or option injection through the repository URL | strict `https://github.com/{owner}/{repo}` parsing, argument arrays, no shell |
| Prompt injection in code or logs | the worker cannot act; output is schema-checked; the gateway decides |
| Model "fixes" a failure by deleting tests | patches touching tests need approval |
| Secret leakage | arguments carry secret *references*; values are injected at execution; logs are redacted |

**Loopback is not enough.** On Docker Desktop, containers can reach services on the host's loopback interface
through `host.docker.internal`. That includes this API, PostgreSQL, RabbitMQ and Ollama. Before the first sandboxed
build, the API therefore requires a token, and the database uses a generated password rather than a default one;
write access to `approvals` would otherwise defeat the gateway. RabbitMQ follows the same rule when it arrives.

**Known limits.** Builds need the network to download dependencies, so the first sandbox version can reach the
internet, and possibly the local network. Ollama has no authentication, so a natively installed instance is
reachable too; running it on the worker's private Docker network avoids that. An egress allow-list is planned.
Containers share a kernel, so this is
not suitable for hostile multi-tenant use without gVisor or microVMs.

## 7. Data model

```mermaid
erDiagram
    projects ||--o{ runs : has
    runs ||--o{ run_steps : contains
    runs ||--o{ actions : requests
    actions ||--o| approvals : "may need"
    runs ||--o{ artifacts : produces
    projects ||--o{ deployments : has
    runs ||--o{ deployments : creates
    runs ||--o{ llm_calls : makes
    runs ||--o{ audit_events : records
```

| Table | Key columns |
|---|---|
| `projects` | `id`, `repo_url` (unique), `name`, `created_at` |
| `runs` | `id`, `project_id`, `kind`, `target_deployment_id`, `commit_sha`, `environment`, `status`, `resume_status`, `repair_attempts`, `cancel_requested`, `failure_reason`, `idempotency_key` (unique), `next_attempt_at`, `lease_owner`, `lease_until`, `version`, timestamps |
| `run_steps` | `id`, `run_id`, `type`, `attempt`, `status`, `result` jsonb, `error`, timestamps; unique (`run_id`, `type`, `attempt`) |
| `actions` | `id`, `run_id`, `step_id`, `agent`, `tool`, `arguments` jsonb, `fingerprint`, `decision`, `reason`, `status`, `outcome` jsonb, timestamps |
| `approvals` | `id`, `action_id` (unique), `status`, `decided_by`, `decided_at`, `expires_at`, `consumed_at` |
| `artifacts` | `id`, `run_id`, `step_id`, `kind` (log, report, binary, patch), `path`, `sha256`, `size_bytes` |
| `deployments` | `id`, `project_id`, `run_id`, `environment`, `image_digest`, `container_id`, `host_port`, `status`, `verified_at` |
| `llm_calls` | `id`, `run_id`, `step_id`, `request_id` (unique), `model`, `prompt_version`, token counts, `duration_ms`, `outcome` |
| `audit_events` | `id`, `run_id`, `actor`, `type`, `payload` jsonb, `created_at`; append-only |
| `outbox` | `id`, `type`, `payload` jsonb, `created_at`, `published_at` |

- `runs.version` gives optimistic locking, so a cancel and a worker update cannot overwrite each other.
- `runs.lease_owner` and `lease_until` let another worker pick up a run whose owner died. `next_attempt_at` keeps
  retry backoff across restarts.
- Queues redeliver. Only the first valid reply matching the current step's `request_id` is stored; late or unknown
  replies are dropped.
- A run with `PATCH` artifacts was built from modified source, so `commit_sha` alone does not identify it.
- Large logs go to files and are referenced from `artifacts`; rows stay small.
- **Agent memory** is two things. Within a run it is `run_steps.result`. Across runs it will be a table mapping a
  normalised failure signature to the fix that worked. A vector store is not justified yet.

Tables are created by the task that first needs them, not up front.

## 8. API

All paths are under `/api/v1`. Errors use RFC 9457 problem details.

| Method and path | Purpose |
|---|---|
| `POST /runs` | start a run; returns 202; accepts `Idempotency-Key` |
| `GET /runs`, `GET /runs/{id}` | list, inspect |
| `POST /runs/{id}/cancel` | request cancellation |
| `GET /runs/{id}/steps` | step history and results |
| `GET /runs/{id}/logs` | log content |
| `GET /runs/{id}/audit` | audit trail |
| `GET /approvals?status=PENDING` | actions waiting for a person |
| `POST /approvals/{id}/approve`, `/reject` | decide |
| `GET /deployments`, `GET /deployments/{id}` | releases and their health |
| `POST /deployments/{id}/rollback` | return to the previous healthy release |
| `WS /ws/runs/{id}` | live run events |

## 9. Code layout

```text
backend/      Java control plane
worker/       Python reasoning worker    (planned)
frontend/     React UI                   (planned)
deploy/       Compose files, dashboards  (planned)
```

The backend is split by feature. Inside a feature, `domain` has no Spring or SQL, `application` holds use cases
and the interfaces they need, and `infrastructure` implements those interfaces.

```text
dev.forge.run          runs, steps, state machine, orchestration
dev.forge.gateway      policy, tool registry, approvals, audit
dev.forge.agent        agent contract and implementations
dev.forge.sandbox      isolated execution
```

A trivial feature does not need all three layers.

## 10. Decisions

| # | Decision | Alternative | Why |
|---|---|---|---|
| 1 | Modular monolith plus one worker | a service per agent | Agents run in sequence and share a run. Ten services would add network failure modes without independent scaling. |
| 2 | Explicit state machine | LLM-driven planning | Transitions can be tested, audited and resumed. |
| 3 | PostgreSQL as the first work queue (`FOR UPDATE SKIP LOCKED`) | RabbitMQ from day one | Changing state and claiming work share a transaction, so there is no dual write. |
| 4 | RabbitMQ arrives with the Python worker | HTTP between them | Inference is slow and may be restarted; a queue gives buffering and redelivery. Publishing uses a transactional outbox. |
| 5 | FORGE-owned Dockerfile templates | buildpacks, or the repository's Dockerfile | Two supported stacks make templates small and reviewable. Buildpacks become attractive once stacks multiply. |
| 6 | Policy behind an interface | calling AEGIS directly | FORGE works and can be tested without AEGIS. |
| 7 | Java 21 as target | Java 25 | Stated project requirement. It has virtual threads, which suit blocking I/O. Newer JDKs can still build it. |
| 8 | Kubernetes after the MVP | Kubernetes first | Docker covers local deployment. Kubernetes will be another deployment adapter. |

### Prior art

[Repo2Run](https://github.com/bytedance/Repo2Run) and [RepoLaunch](https://github.com/microsoft/RepoLaunch) use
LLM agents to make repositories build in Docker. They focus on producing working environments. FORGE differs in
emphasis: a deterministic path first, and policy, approval and audit around every action.
