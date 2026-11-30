import json
from pathlib import Path

import pytest

from eval_harness.models.mock import MockModel
from eval_harness.runner import MAX_PROMPT_CHARS, TaskConfig, build_prompt, run_evaluation
from eval_harness.types import EvalRecord


def write_dataset(path: Path) -> None:
    rows = [
        {"id": "r1", "input": "2+2?", "expected": "4"},
        {"id": "r2", "input": "Sky color?", "expected": "blue"},
    ]
    with path.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(json.dumps(row) + "\n")


def test_run_evaluation(tmp_path: Path) -> None:
    dataset_path = tmp_path / "data.jsonl"
    write_dataset(dataset_path)

    task = TaskConfig(
        name="unit-test",
        dataset_path=dataset_path,
        metrics=["accuracy"],
        prompt_template="Question: {input}\nAnswer:",
    )
    result = run_evaluation(task, MockModel(), tmp_path, run_name="run-1")
    summary = result["summary"]

    assert summary["total_records"] == 2
    assert summary["metrics"]["accuracy"] == 1.0
    assert Path(result["run_dir"]).exists()


def test_build_prompt_preserves_plain_substitution() -> None:
    record = EvalRecord(record_id="r1", input="{context}")
    assert (
        build_prompt(record, "{{{id}}} {input} {context} {expected}/{unknown}")
        == "{r1} {context} N/A /"
    )
    assert build_prompt(record, "") == ""


@pytest.mark.parametrize(
    "template", ["{input:>12}", "{input:{expected}}", "{input!r}", "{input[0]}", "{input.upper}"]
)
def test_build_prompt_rejects_formatting_directives(template: str) -> None:
    record = EvalRecord(record_id="r1", input="hi", expected="12")
    with pytest.raises(ValueError, match="simple named placeholders"):
        build_prompt(record, template)


def test_build_prompt_limits_total_expansion() -> None:
    record = EvalRecord(record_id="r1", input="x" * (MAX_PROMPT_CHARS // 2))
    assert len(build_prompt(record, "{input}{input}")) == MAX_PROMPT_CHARS
    with pytest.raises(ValueError, match="Rendered prompt exceeds"):
        build_prompt(record, "{input}{input}!")
