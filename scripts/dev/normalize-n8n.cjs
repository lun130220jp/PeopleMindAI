// Run inside n8n. Change only the three known backend callback URLs; keep credentials and node bodies.
const fs = require('node:fs');
const os = require('node:os');
const path = require('node:path');
const { spawnSync } = require('node:child_process');
const callbacks = {
  pmLeaveSubmit01: '/internal/v1/workflow/notifications',
  pmBusinessEvt01: '/internal/v1/workflow/notifications',
  pmMonthlyReport1: '/internal/v1/workflow/reports/monthly',
};
const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'pm-dev-workflows-'));
fs.chmodSync(dir, 0o700);
function cli(args) {
  const result = spawnSync('n8n', args, { encoding: 'utf8' });
  if (result.status !== 0) throw new Error('n8n CLI failed; no credentials or workflow payload printed');
}
try {
  const file = path.join(dir, 'workflows.json');
  cli(['export:workflow', '--all', `--output=${file}`]);
  const workflows = JSON.parse(fs.readFileSync(file, 'utf8'));
  const needsChange = workflow => workflow.nodes.some(node =>
    node.type === 'n8n-nodes-base.httpRequest' &&
    ['http://host.docker.internal:8080', 'http://localhost:8080'].some(
      base => node.parameters.url === base + callbacks[workflow.id]));
  // Never publish unrelated draft edits or activate a disabled workflow.
  const blocked = workflows.some(workflow => callbacks[workflow.id] && needsChange(workflow) &&
    workflow.active && (!workflow.activeVersionId || workflow.activeVersionId !== workflow.versionId));
  if (blocked) {
    console.log(JSON.stringify({ changed: 0, blocked: true }));
    process.exitCode = 0;
  } else {
  let changed = 0;
  for (const workflow of workflows) {
    const suffix = callbacks[workflow.id];
    if (!suffix) continue;
    let dirty = false;
    for (const node of workflow.nodes) {
      if (node.type !== 'n8n-nodes-base.httpRequest') continue;
      if (['http://host.docker.internal:8080', 'http://localhost:8080'].some(
        base => node.parameters.url === base + suffix,
      )) {
        node.parameters.url = 'http://backend:8080' + suffix;
        dirty = true;
      }
    }
    if (!dirty) continue;
    fs.writeFileSync(file, JSON.stringify([workflow]), { mode: 0o600 });
    cli(['import:workflow', `--input=${file}`]);
    if (workflow.active) cli(['publish:workflow', `--id=${workflow.id}`]);
    changed++;
  }
  console.log(JSON.stringify({ changed }));
  }
} finally {
  fs.rmSync(dir, { recursive: true, force: true });
}
