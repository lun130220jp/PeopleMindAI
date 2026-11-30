# PeopleMind AI

以 Java / Spring 與 Python 實作 RAG 及 AI Agent 的個人專案，使用虛構公司的 HR 情境練習文件檢索、工具呼叫及人工審批。

本專案採用 **AI-assisted development**，用於本地展示與實驗，使用合成資料。

## 展示內容

| 情境 | 實作重點 | 展示時要檢查 |
|---|---|---|
| Knowledge AI | 文件解析、分塊、embedding、Qdrant、BM25 / RRF、reranking、引用 | 同一問題在不同 tenant 只取得獲授權來源；沒來源時不捏造答案 |
| HR Leave Agent | LangGraph、MCP、草稿、員工確認、主管審批、checkpoint | 模型不能批准年假；重試不重複建立業務操作 |
| Monthly HR Report Agent | 固定報表、SQL 指標快照、受驗證的摘要、人工發布 | 數字取自業務資料；模型不能自行改數字或發布 |

全部示範資料為合成資料，使用 Apex / Nova 兩個虛構 tenant。CV、前僱主文件、真實員工資料及本機 credentials 不屬於公開資料集。

## 架構及取捨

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

這張圖顯示目前主要元件及資料存取邊界，閱讀順序由 React 到 Spring，再到資料及模型。Spring 負責身份、tenant、ACL、業務規則、RAG 與模型存取；Python 負責受限制的 Agent workflow，不能直接連接 business DB 或 Qdrant。

例如員工提出請假要求，Agent 可以準備草稿，最後的確認與審批仍由 Spring API 驗證。若 delegation token 或 scope 無效，MCP 呼叫必須被拒絕。一般 Chat 的本人年假餘額查詢則在 Java 內同步完成模型選擇及工具驗證，不經 Python job 或 MCP HTTP；它與需要 checkpoint 的工作流程不同。

Java / Python 分工增加了部署與合約維護成本，但讓業務授權集中在 Spring。LangGraph 用於有狀態及可暫停的工作流程；固定指標及年假計算使用 deterministic code。Compose 是主要展示入口，Kind / Kubernetes、observability 及 CI/CD 是延伸實作。

詳見[架構](docs/architecture.md)、[RAG 設計](docs/rag-design.md)、[Agent 設計](docs/agent-design.md)及[架構決策](docs/adr/)。圖表顯示主要元件及存取邊界；實際部署以 Compose 設定為準。

## 本地啟動

建議 8 logical cores、16 GB RAM、30 GB 可用空間。需要 Docker Engine / Compose v2、GNU Make、bash、openssl、curl 及 Node.js 24；Windows 的 bootstrap 使用 WSL2。版本與驗證來源見[依賴版本](docs/dependency-versions.md)。首次啟動會下載模型，耗時取決於網絡及硬件。

```bash
make bootstrap
make smoke
make down
# 之後啟動
make up
```

前端為 http://localhost:3000，n8n Editor 為 http://127.0.0.1:5678。Bootstrap 產生本機 secrets 及隨機 demo 密碼；登入方式見[Demo 指南](docs/demo-guide.md)。不要把 credentials 加進 README、截圖或錄影。

本機 Java / frontend / Ollama 開發切換見[本機開發指南](docs/local-development.md)。完整操作與進階部署見[部署指南](docs/deployment-guide.md)。

## 測試與已知限制

以下是重現命令，本次文件整理沒有重跑 runtime 測試；過往結果的環境及日期應以對應紀錄為準。

```bash
cd backend
./mvnw verify
cd ../agent-service
uv run pytest
cd ../frontend
npm ci
npm run typecheck
npm run lint
npm test
npm run build
cd ..
bash scripts/validate-contracts.sh
```

Default 測試與真實模型評估分開。執行 live 檢查前先啟動所需服務，並閱讀[評估報告](docs/evaluation-report.md)及[Demo 指南](docs/demo-guide.md)。

- 歷史 M8 評估包含 100 個 synthetic cases；held-out answer correctness 為 **81.0%**，低於 **85%** 目標，release gate 未達標。這不代表所有 RAG 問答的泛化準確率。
- 人工答案覆核仍未完成；cloud model 路徑未經 live 驗證。
- Kind 紀錄屬單節點展示，不能證明 production HA、容量或 SLA。本機 LLM 延遲會受 CPU / RAM 影響。
- 已知問題、歷史修正及待驗證項目見[限制](docs/known-limitations.md)。歷史證據沒有在這次整理中重新認證。

## 技術文件

- [API / MCP / JSON Schema 合約](contracts/)與[API 指南](docs/api-guide.md)
- [安全設計](docs/security-design.md)與[Threat model](docs/threat-model.md)
- [測試及評估報告](docs/evaluation-report.md)

## License

專案程式以 [MIT](LICENSE) 發佈。第三方軟件沿用各自授權；n8n 使用 Sustainable Use License。
