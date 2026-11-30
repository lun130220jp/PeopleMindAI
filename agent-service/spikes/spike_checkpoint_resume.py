"""M0 spike 4: LangGraph PostgresSaver interrupt -> process exit -> new process resume.

Usage (two separate OS processes, proving durable state, not in-memory):
    uv run python spikes/spike_checkpoint_resume.py start <thread_id>
    uv run python spikes/spike_checkpoint_resume.py resume <thread_id> approve
Uses the dedicated agent database (peoplemind_agent); never the business database.
"""

import os
import sys
from typing import TypedDict

from langgraph.checkpoint.postgres import PostgresSaver
from langgraph.graph import END, START, StateGraph
from langgraph.types import Command, interrupt


class State(TypedDict, total=False):
    request: str
    plan: str
    decision: str
    result: str
    pid_trace: list[int]


def plan(state: State) -> State:
    return {"plan": f"draft leave request for: {state['request']}", "pid_trace": [os.getpid()]}


def human_review(state: State) -> State:
    decision = interrupt({"type": "HITL_CONFIRMATION", "plan": state["plan"]})
    return {"decision": decision, "pid_trace": state["pid_trace"] + [os.getpid()]}


def finish(state: State) -> State:
    outcome = "submitted-draft" if state["decision"] == "approve" else "cancelled"
    return {"result": outcome, "pid_trace": state["pid_trace"] + [os.getpid()]}


def conn_string() -> str:
    return (
        f"postgresql://{os.environ['AGENT_DB_USER']}:{os.environ['AGENT_DB_PASSWORD']}"
        f"@{os.environ['DB_HOST']}:{os.environ.get('DB_PORT', '5432')}/{os.environ['AGENT_DB_NAME']}"
    )


def build(saver: PostgresSaver):
    g = StateGraph(State)
    g.add_node("plan", plan)
    g.add_node("human_review", human_review)
    g.add_node("finish", finish)
    g.add_edge(START, "plan")
    g.add_edge("plan", "human_review")
    g.add_edge("human_review", "finish")
    g.add_edge("finish", END)
    return g.compile(checkpointer=saver)


def main() -> None:
    mode, thread_id = sys.argv[1], sys.argv[2]
    cfg = {"configurable": {"thread_id": thread_id}}
    with PostgresSaver.from_conn_string(conn_string()) as saver:
        saver.setup()
        graph = build(saver)
        if mode == "start":
            out = graph.invoke({"request": "2 days annual leave"}, cfg)
            print("pid", os.getpid(), "interrupt payload:", out.get("__interrupt__"))
            print("next nodes:", graph.get_state(cfg).next)
        else:
            out = graph.invoke(Command(resume=sys.argv[3]), cfg)
            print("pid", os.getpid(), "final state:", out)
            assert out["result"] in ("submitted-draft", "cancelled")
            assert out["pid_trace"][0] != os.getpid(), "resume must run in a different process"
            print("PASS: resumed in a new process from PostgresSaver checkpoint")


if __name__ == "__main__":
    main()
