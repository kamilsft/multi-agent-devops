# Roadmap

A ticked box means implemented, tested and committed. Milestones 0-5 are the MVP.

## 0. Foundation
- [x] 0.1 Backend skeleton, health endpoint, project documents
- [x] 0.2 CI: build and test pull requests and `main`

## 1. Run lifecycle
- [ ] 1.1 Run state machine as plain Java, with transition tests
- [ ] 1.2 PostgreSQL with a generated password, Flyway, `projects` and `runs`, Testcontainers tests
- [ ] 1.3 `POST /runs`, `GET /runs`, repository URL validation, problem-details errors
- [ ] 1.4 API token authentication
- [ ] 1.5 Agent contract and orchestrator loop, using stub agents
- [ ] 1.6 Worker claiming with leases, retry with backoff, resume after a crash

## 2. Gateway and sandbox
- [ ] 2.1 Tool registry with per-agent permissions
- [ ] 2.2 Policy decision point and local rules
- [ ] 2.3 Execution Gateway with `actions` and `audit_events`
- [ ] 2.4 Approvals: park, approve or reject, resume
- [ ] 2.5 Docker sandbox executor with resource limits and safe workspace access

## 3. Analyse, build, test
- [ ] 3.1 Repository agent: clone and detect Spring Boot or FastAPI
- [ ] 3.2 Build agent
- [ ] 3.3 Testing agent with structured reports
- [ ] 3.4 Sample applications, both healthy and deliberately broken

## 4. Package and deploy locally
- [ ] 4.1 Docker agent: Dockerfile templates and image build
- [ ] 4.2 Deployment agent and health verification
- [ ] 4.3 Recovery agent: roll back to the last healthy release
- [ ] 4.4 Production environment always requires approval

## 5. Repair with a local model
- [ ] 5.1 Failure classification and log reduction, no LLM
- [ ] 5.2 Python worker, RabbitMQ, transactional outbox
- [ ] 5.3 Ollama client with structured output
- [ ] 5.4 Debugging agent: propose, check, store and apply a patch
- [ ] 5.5 Evaluation set from the broken samples; report the repair rate

## After the MVP
- [ ] 6. React UI with live run events and an approval inbox
- [ ] 7. Security agent, Monitoring agent, Prometheus and Grafana, sandbox egress allow-list
- [ ] 8. AEGIS adapter, MCP server, pull requests with repairs
- [ ] 9. Kubernetes deployment adapter on a local cluster

## Open questions
- Licence for the open-source release
- AEGIS: location and API
