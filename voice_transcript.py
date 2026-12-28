"""Import completed speech as a separate, display-only Codex chat."""
from datetime import datetime, timezone
import json
from pathlib import Path
from uuid import uuid4


def exchanges(messages):
    """Join consecutive fragments without inventing missing questions or replies."""
    questions, answers = [], []
    for role, text in messages:
        if role == "user":
            if answers:
                yield "\n".join(questions), "\n".join(answers)
                questions, answers = [], []
            questions.append(text)
        elif role == "assistant" and questions:
            answers.append(text)
    if answers:
        yield "\n".join(questions), "\n".join(answers)


async def import_chat(rpc, folder, project, source, pairs, check):
    """Use the app-server's fork-by-path API. Never write to Codex's own files."""
    now = datetime.now(timezone.utc)
    stamp = now.isoformat(timespec="milliseconds").replace("+00:00", "Z")
    origin = str(uuid4())
    path = Path(folder) / f"rollout-{stamp[:19].replace(':', '-')}-{origin}.jsonl"
    root = str(project.root)
    # The source is private and temporary. Only display events are imported:
    # no response items, live input, delegated tasks, goals or tool calls.
    with path.open("x", encoding="utf-8") as out:
        path.chmod(0o600)

        def write(kind, **payload):
            line = dict(timestamp=stamp, type=kind, payload=payload)
            out.write(json.dumps(line, ensure_ascii=False) + "\n")

        write("session_meta", id=origin, timestamp=stamp, cwd=root, originator="macpilot_voice_export",
              cli_version=source["cliVersion"], source="vscode", model_provider="openai")
        for question, answer in pairs:
            turn = str(uuid4())
            write("event_msg", type="task_started", turn_id=turn)
            write("event_msg", type="user_message", message=question, images=[], local_images=[], text_elements=[])
            write("event_msg", type="agent_message", message=answer, phase="final_answer")
            write("event_msg", type="task_complete", turn_id=turn, last_agent_message=answer)

    check()
    result = await rpc("thread/fork", dict(
        path=str(path), threadId=origin, cwd=root, threadSource="macpilot_voice_history",
        sandbox="read-only", approvalPolicy="on-request", deferGoalContinuation=True,
        excludeTurns=True, ephemeral=False))
    copy = result["thread"]
    ident = copy["id"]
    if (not ident or ident in (origin, source["id"]) or result["cwd"] != root
            or result["sandbox"]["type"] != "readOnly" or copy.get("ephemeral")):
        raise ValueError("unexpected transcript branch")
    check()
    title = f"MacPilot · {project.root.name} · 语音记录 {now.astimezone():%m-%d %H:%M:%S}"
    await rpc("thread/name/set", dict(threadId=ident, name=title))
    project_id = source.get("projectId")
    if project_id and copy.get("projectId") != project_id:
        check()
        await rpc("thread/metadata/update", dict(threadId=ident, projectId=project_id))
