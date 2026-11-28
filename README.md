# eWallet (ewallet-lab)

Study clone of a Vietnamese e-wallet, built by a 5-agent "AI Factory" (`.claude/agents/`).
Moved here from `fullstack-engineering-learning` on 2026-11-29 with its git history.

| Path | Contents |
|---|---|
| `backend/` | Spring Boot microservices + Go mock gateway, Helm chart, scripts. Start with `backend/CLAUDE.md`, `backend/DESIGN.md`, `backend/README.md`. |
| `frontend/` | Module Federation shell + micro-frontends. See `frontend/CLAUDE.md`. |
| `docs/` | Developer docs site. |
| `.claude/agents/`, `.claude/agent-mailbox.json` | Agent definitions and the shared mailbox. |

Local lab runs on Kiri k8s (`kubectl --context kiri`); see `backend/README.md`.
