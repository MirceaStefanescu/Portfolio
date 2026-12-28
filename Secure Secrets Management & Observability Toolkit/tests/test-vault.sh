#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
export ALERT_WEBHOOK_TOKEN="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
export GRAFANA_ADMIN_PASSWORD="$(od -An -N32 -tx1 /dev/urandom | tr -d ' \n')"
project="portfolio-secrets-test-$(date +%s)-$$"
compose=(docker compose -p "$project" -f docker-compose.yml -f tests/compose.test.yml)
if [[ -n "$(docker ps -aq --filter "label=com.docker.compose.project=$project")$(docker volume ls -q --filter "label=com.docker.compose.project=$project")$(docker network ls -q --filter "label=com.docker.compose.project=$project")" ]]; then
  echo "Refusing to reuse an existing test project" >&2
  exit 1
fi
cleanup() {
  result=$?
  trap - EXIT
  if (( result != 0 )); then
    "${compose[@]}" logs --no-color app vault-init || true
  fi
  "${compose[@]}" down --volumes --remove-orphans || result=1
  exit "$result"
}
trap cleanup EXIT
"${compose[@]}" up --detach --no-deps --build vault vault-init app
ready=false
for ((attempt=0; attempt<60; attempt++)); do
  if "${compose[@]}" exec -T app node -e '
    fetch("http://127.0.0.1:8080/health")
      .then(response => response.json())
      .then(body => { if (body.vault !== "ok") process.exit(1); })
      .catch(() => process.exit(1));' >/dev/null 2>&1; then
    ready=true
    break
  fi
  sleep 2
done
if [[ "$ready" != true ]]; then
  echo "Application could not read its secret through AppRole" >&2
  exit 1
fi
init_id=$("${compose[@]}" ps --all --quiet vault-init)
[[ -n "$init_id" ]]
[[ "$(docker inspect --format '{{.State.Status}} {{.State.ExitCode}}' "$init_id")" == "exited 0" ]]
"${compose[@]}" exec -T vault sh -c 'test -s /vault/logs/audit.log'
"${compose[@]}" exec -T app node --input-type=module <<'NODE'
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";

const url = "http://127.0.0.1:8080/alerts";
const readInbox = async () => (await fetch(url)).json();
const send = (name, count, authorization) => fetch(url, {
  method: "POST",
  headers: { "Content-Type": "application/json", ...(authorization && { Authorization: authorization }) },
  body: JSON.stringify({
    alerts: Array.from({ length: count }, () => ({ status: "resolved", labels: { alertname: name } }))
  })
});

const authorized = await send("rotation-recovered", 1, `Bearer ${process.env.ALERT_WEBHOOK_TOKEN}`);
assert.equal(authorized.status, 200);
assert.deepEqual(await authorized.json(), { accepted: 1 });
const history = await readInbox();
assert.equal(history.length, 1);
assert.equal(history[0].name, "rotation-recovered");
assert.equal(history[0].status, "resolved");
for (const authorization of [undefined, "Bearer incorrect"]) {
  const response = await send("untrusted-event", 100, authorization);
  assert.equal(response.status, 401);
  await response.text();
}
assert.deepEqual(await readInbox(), history);
assert.ok(!readFileSync("/var/log/app/app.log", "utf8").includes("untrusted-event"));
NODE
echo "PASS: Vault bootstrap, AppRole secret read and audit file"
echo "PASS: authenticated alert delivery and rejected inbox writes"
