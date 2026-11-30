import assert from 'node:assert/strict';
import fs from 'node:fs';
import vm from 'node:vm';
import path from 'node:path';
import { createRequire } from 'node:module';
import { test } from 'node:test';
const require = createRequire(import.meta.url);
const code = fs.readFileSync(new URL('../dev/normalize-n8n.cjs', import.meta.url), 'utf8');

function StubN8nCli(workflows) {
  const mutations = [];
  const output = [];
  const context = {
    require(name) {
      if (name !== 'node:child_process') return require(name);
      return { spawnSync(_command, args) {
        const file = args.find(arg => arg.startsWith('--output=') || arg.startsWith('--input='))?.split('=').slice(1).join('=');
        if (args[0] === 'export:workflow') fs.writeFileSync(file, JSON.stringify(workflows));
        else mutations.push({ command: args[0], workflow: file ? JSON.parse(fs.readFileSync(file, 'utf8'))[0] : null });
        return { status: 0 };
      } };
    },
    console: { log(value) { output.push(JSON.parse(value)); } },
    process: { exitCode: undefined },
  };
  vm.runInNewContext(code, context);
  return { mutations, result: output[0] };
}

function workflow(overrides = {}) {
  return { id: 'pmLeaveSubmit01', active: true, versionId: 'published', activeVersionId: 'published',
    nodes: [{ type: 'n8n-nodes-base.httpRequest', parameters: {
      url: 'http://host.docker.internal:8080/internal/v1/workflow/notifications',
      method: 'POST', jsonBody: 'preserve-original-body',
    }, credentials: { httpHeaderAuth: { id: 'keep-credential' } } }], ...overrides };
}

test('n8n repairs only the known callback and preserves credentials/body', () => {
  const { mutations, result } = StubN8nCli([workflow()]);
  assert.equal(result.changed, 1);
  assert.deepEqual(mutations.map(m => m.command), ['import:workflow', 'publish:workflow']);
  const node = mutations[0].workflow.nodes[0];
  assert.equal(node.parameters.url, 'http://backend:8080/internal/v1/workflow/notifications');
  assert.equal(node.parameters.jsonBody, 'preserve-original-body');
  assert.equal(node.credentials.httpHeaderAuth.id, 'keep-credential');
});

test('n8n repair never activates a disabled workflow', () => {
  const { mutations } = StubN8nCli([workflow({ active: false })]);
  assert.deepEqual(mutations.map(m => m.command), ['import:workflow']);
  assert.equal(mutations[0].workflow.active, false);
});

test('n8n draft conflict blocks all imports and publications', () => {
  const { mutations, result } = StubN8nCli([workflow(), workflow({ versionId: 'unpublished-edit' })]);
  assert.equal(result.blocked, true);
  assert.deepEqual(mutations, []);
});

test('n8n repair is idempotent and ignores unrelated workflow ids', () => {
  const normalized = workflow();
  normalized.nodes[0].parameters.url = 'http://backend:8080/internal/v1/workflow/notifications';
  const { mutations, result } = StubN8nCli([normalized, workflow({ id: 'unrelated' })]);
  assert.equal(result.changed, 0);
  assert.deepEqual(mutations, []);
});
