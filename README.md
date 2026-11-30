# PeopleMind AI

A personal project built with Java / Spring and Python to explore retrieval-augmented generation (RAG) and AI agents through fictional HR scenarios: document retrieval, tool calling, and human approval.

The project uses **AI-assisted development** and synthetic data for local demonstrations and experimentation.

## Demo scenarios

| Scenario                | Implementation                                                                                    | What to verify                                                                                 |
| ----------------------- | ------------------------------------------------------------------------------------------------- | ---------------------------------------------------------------------------------------------- |
| Knowledge AI            | Document parsing, chunking, embeddings, Qdrant, BM25 / RRF, reranking, and citations              | Each tenant receives only authorized sources; answers without supporting sources are declined. |
| HR Leave Agent          | LangGraph, MCP, drafts, employee confirmation, manager approval, and checkpoints                  | The model cannot approve leave; retries do not duplicate business operations.                  |
| Monthly HR Report Agent | Fixed report structure, SQL metric snapshots, validated summaries, and human publication approval | Numbers come from business data; the model cannot change metrics or publish independently.     |

The demo uses two fictional tenants, Apex and Nova. CVs, former employers' documents, real employee data, and local credentials are outside the public dataset.

## Architecture and tradeoffs

```mermaid
flowchart LR
    U[React / nginx] -->|Public API / SSE| J[Spring Boot / Spring AI]
    J --> P[(PostgreSQL business DB)]
    J --> Q[(Qdrant)]
    J --> O[Ollama]
    W[Python LangGraph worker] -->|Delegated MCP / internal REST| J
    W --> C[(PostgreSQL checkpoint DB)]
    N[n8n] -->|Authenticated internal API| J
```

Spring owns authentication, tenant isolation, access control, business rules, RAG, and model access. Python runs constrained agent workflows without direct access to the business database or Qdrant. The diagram shows the main components and access boundaries; [compose.yaml](compose.yaml) defines the deployment, including the Python API / reranker service.

For example, the leave agent can prepare a draft, but Spring APIs validate employee confirmation and manager approval. MCP calls with invalid delegation tokens or scopes must be rejected. Personal leave-balance queries in ordinary chat run synchronously in Java, including model selection and tool validation; they do not use a Python job or MCP HTTP call.

Splitting Java and Python adds deployment and contract maintenance costs while keeping business authorization centralized in Spring. LangGraph supports stateful workflows that can pause and resume; fixed metrics and leave calculations use deterministic code. Docker Compose is the main demo entry point. Kind / Kubernetes, observability, and CI/CD are additional implementations.

## Run locally

Recommended resources: 8 logical CPU cores, 16 GB RAM, and 30 GB of available disk space. Install Docker Engine with Compose v2, GNU Make, Bash, OpenSSL, curl, and Node.js 24. On Windows, run the Bash / Make commands in WSL2 with Docker integration enabled. The first startup downloads models, so completion time depends on your network and hardware.

Run these commands from the repository root:

```bash
# First run: generate secrets, build, start, download models, seed, and smoke-test.
make bootstrap

# Check the running services.
make smoke

# Stop services while keeping volumes.
make down

# Start an already initialized environment.
make up
```

The web UI is available at <http://localhost:3000> by default (configurable through `FRONTEND_PORT`). The n8n editor is available at <http://127.0.0.1:5678>.

If bootstrap fails while fetching an image with `TLS handshake timeout`, Docker could not complete a secure connection to the registry. The agent build uses Astral's official Docker Hub image, `docker.io/astral/uv:0.13.4`, to avoid requiring GHCR access. If your log still mentions `ghcr.io/astral-sh/uv`, use the updated [agent Dockerfile](agent-service/Dockerfile), then rerun `make bootstrap`; existing generated secrets are preserved. If Docker Hub also times out, check Docker Desktop's proxy / VPN connectivity and retry the image pull with `docker pull docker.io/astral/uv:0.13.4`.

Bootstrap generates local secrets and random demo passwords. To sign in, use a row from the locally generated `secrets/demo-credentials.txt`: enter its tenant, username, and password in the **Tenant Code**, **Username**, and **Password** fields. The n8n owner credentials are stored in the locally generated `.env` under `N8N_OWNER_EMAIL` and `N8N_OWNER_PASSWORD`. Keep credentials out of commits, screenshots, and recordings.

Use `make help` to list available commands. For mixed host / container development, `make dev LOCAL=backend,frontend,ollama` prepares the selected services to run on the host; start those host processes separately. See the [development mode script](scripts/dev.mjs) and [Makefile](Makefile) for options. The [backend build configuration](backend/pom.xml), [Python project configuration](agent-service/pyproject.toml), and [frontend package manifest](frontend/package.json) specify application dependencies.

## Tests and evaluation

The commands below reproduce the regular checks. Backend tests require JDK 21 and a running Docker daemon for Testcontainers. Python tests require Python 3.12 and uv; frontend checks require Node.js 24 and npm. Contract validation also uses uv and Python 3.12. Run these commands in Bash from the repository root:

```bash
cd backend
./mvnw verify
cd ../agent-service
uv run --frozen pytest --cov=app --cov-report=term --cov-fail-under=75
cd ../frontend
npm ci
npm run typecheck
npm run lint
npm test
npm run build
cd ..
bash scripts/validate-contracts.sh
```

Regular tests and live model evaluations are separate. Start the required services before running live checks such as `make rag-check`, `make agent-leave-check`, or `make agent-report-check`. See the [Makefile](Makefile) for prerequisites and commands. These runtime checks were not rerun for this README update.

Known limitations and historical evidence:

- The recorded M8 evaluation covers 100 synthetic cases. Held-out answer correctness was **81.0%**, below the **85%** target, so that release gate failed. This result does not establish general RAG accuracy. See the [recorded results](docs/evidence/m8/evaluation-results.json) for the environment, timestamps, metrics, and gates.
- Human answer review remains incomplete; see the [review sheet](evaluations/human-review/review-sheet.csv). The cloud-model path has not been verified with live tests.
- The Kind setup is a single-node demonstration and does not establish production high availability, capacity, or an SLA. Local model latency depends on CPU and memory resources.
- Historical results have not been revalidated for this documentation update.

## License

Project code is released under the [MIT License](LICENSE). Third-party software retains its own licenses; n8n uses the Sustainable Use License.
