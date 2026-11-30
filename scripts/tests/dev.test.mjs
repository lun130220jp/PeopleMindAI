import assert from 'node:assert/strict';
import fs from 'node:fs';
import os from 'node:os';
import path from 'node:path';
import http from 'node:http';
import { once } from 'node:events';
import { test } from 'node:test';
import { localServices, modePlan, hostEnvironment, checkLocalOllama, dotenv, mergeDocuments } from '../dev.mjs';

test('all eight modes select only their intended application and model processes', () => {
  for (const local of [[], ['backend'], ['frontend'], ['backend', 'frontend'],
    ['ollama'], ['backend', 'ollama'], ['frontend', 'ollama'], ['backend', 'frontend', 'ollama']]) {
    const plan = modePlan(local);
    assert.equal(plan.files.includes('compose.dev-backend.yaml'), local.includes('backend'));
    assert.equal(plan.files.includes('compose.dev-ollama.yaml'), local.includes('ollama'));
    assert.deepEqual(plan.infrastructure, local.includes('ollama') ? ['postgres', 'qdrant'] : ['postgres', 'qdrant', 'ollama']);
    assert.ok(!plan.services.includes('ollama'));
    assert.equal(plan.services.includes('frontend'), !local.includes('frontend'));
    assert.equal(plan.services.includes('dev-gateway'), local.length > 0);
    assert.ok(plan.files.includes('compose.runtime.yaml'));
    assert.ok(plan.services.includes('backend')); // Real Java or relay, same DNS identity.
    assert.ok(plan.services.includes('agent-worker'));
  }
});

test('invalid or ambiguous local selections fail before Docker is touched', () => {
  for (const value of ['', 'agent', 'backend; echo unsafe', '../backend']) {
    assert.throws(() => localServices(value));
  }
  assert.deepEqual(localServices('frontend,backend,backend'), ['backend', 'frontend']);
  assert.deepEqual(localServices('ollama'), ['ollama']);
  assert.deepEqual(localServices('ollama,backend,ollama'), ['backend', 'ollama']);
  assert.deepEqual(localServices('ollama, frontend, backend'), ['backend', 'frontend', 'ollama']);
});

test('host environment retains backend allow-list and rewrites container-only addresses', () => {
  const result = hostEnvironment({ DB_PASSWORD: 'test-password', JWT_ISSUER: 'test-issuer' }, '/project');
  assert.equal(result.DB_PASSWORD, 'test-password');
  assert.equal(result.JWT_ISSUER, 'test-issuer');
  assert.equal(result.N8N_BASE_URL, 'http://127.0.0.1:5678');
  assert.equal(result.OLLAMA_BASE_URL, 'http://127.0.0.1:11435');
  assert.ok(!Object.hasOwn(result, 'POSTGRES_SUPERUSER_PASSWORD'));
  assert.ok(!Object.hasOwn(result, 'AGENT_DB_PASSWORD'));
  assert.equal(result.FLYWAY_ENABLED, 'false');
  assert.equal(result.DEMO_SEED_ENABLED, 'false');
});

test('local Java selects native Ollama only when requested, and switching back restores the Docker port', () => {
  const environment = { LOCAL_CHAT_MODEL: 'qwen3:4b', LOCAL_EMBEDDING_MODEL: 'qwen3-embedding:0.6b' };
  const native = hostEnvironment(environment, '/project', ['backend', 'ollama']);
  assert.equal(native.OLLAMA_BASE_URL, 'http://127.0.0.1:11434');
  assert.equal(native.LOCAL_CHAT_MODEL, environment.LOCAL_CHAT_MODEL);
  assert.equal(native.LOCAL_EMBEDDING_MODEL, environment.LOCAL_EMBEDDING_MODEL);
  assert.equal(hostEnvironment(native, '/project', ['backend']).OLLAMA_BASE_URL, 'http://127.0.0.1:11435');
});

const requiredModels = { LOCAL_CHAT_MODEL: 'qwen3:4b', LOCAL_EMBEDDING_MODEL: 'qwen3-embedding:0.6b' };

async function StubOllamaServer(t, body, status = 200) {
  const server = http.createServer((request, response) => {
    assert.equal(request.url, '/api/tags');
    response.writeHead(status, { 'Content-Type': 'application/json' });
    response.end(typeof body === 'string' ? body : JSON.stringify(body));
  });
  server.listen(0, '127.0.0.1');
  await once(server, 'listening');
  t.after(() => new Promise(resolve => {
    server.close(resolve);
    server.closeAllConnections();
  }));
  return `http://127.0.0.1:${server.address().port}`;
}

test('native preflight accepts both configured models without triggering inference or pulls', async t => {
  const url = await StubOllamaServer(t, { models: Object.values(requiredModels).map(name => ({ name })) });
  await checkLocalOllama(requiredModels, url);
});

test('native preflight reports missing host models even when Docker already has them', async t => {
  const url = await StubOllamaServer(t, { models: [{ name: requiredModels.LOCAL_CHAT_MODEL }] });
  await assert.rejects(checkLocalOllama(requiredModels, url), /missing configured models: qwen3-embedding:0.6b/);
});

test('native preflight refuses an empty model store', async t => {
  const url = await StubOllamaServer(t, { models: [] });
  await assert.rejects(checkLocalOllama(requiredModels, url), /ollama pull/);
});

test('native preflight rejects unavailable or malformed APIs without disclosing response bodies', async t => {
  for (const [body, status] of [['private upstream error', 503], ['not JSON', 200],
    [{}, 200], [{ models: [null] }, 200]]) {
    const url = await StubOllamaServer(t, body, status);
    await assert.rejects(checkLocalOllama(requiredModels, url), error => {
      assert.match(error.message, /Native Ollama is unavailable/);
      assert.ok(!error.message.includes('private upstream error'));
      return true;
    });
  }
});

test('dotenv retains literal special characters and rejects extra lines', () => {
  assert.equal(dotenv({ TEST_SECRET: 'a$# b"c' }), 'TEST_SECRET="a$# b\\"c"\n');
  assert.throws(() => dotenv({ TEST_SECRET: 'first\nINJECTED=yes' }));
});

function temporary(testContext) {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'peoplemind-dev-test-'));
  testContext.after(() => fs.rmSync(dir, { recursive: true, force: true }));
  const source = path.join(dir, 'source');
  const destination = path.join(dir, 'destination');
  fs.mkdirSync(source);
  fs.mkdirSync(destination);
  return { source, destination };
}

test('document migration preserves existing local documents and merges identical volume copies', t => {
  const { source, destination } = temporary(t);
  fs.writeFileSync(path.join(source, 'shared'), 'same');
  fs.writeFileSync(path.join(destination, 'shared'), 'same');
  fs.writeFileSync(path.join(destination, 'local-only'), 'local');
  fs.mkdirSync(path.join(source, 'tenant'));
  fs.writeFileSync(path.join(source, 'tenant/new'), 'new');
  mergeDocuments(source, destination);
  assert.equal(fs.readFileSync(path.join(destination, 'tenant/new'), 'utf8'), 'new');
  assert.equal(fs.readFileSync(path.join(destination, 'local-only'), 'utf8'), 'local');
});

test('a conflicting document aborts the entire copy without overwriting either source', t => {
  const { source, destination } = temporary(t);
  fs.writeFileSync(path.join(source, 'a-new'), 'new');
  fs.writeFileSync(path.join(source, 'z-conflict'), 'volume');
  fs.writeFileSync(path.join(destination, 'z-conflict'), 'local');
  assert.throws(() => mergeDocuments(source, destination), /conflict/);
  assert.ok(!fs.existsSync(path.join(destination, 'a-new')));
  assert.equal(fs.readFileSync(path.join(destination, 'z-conflict'), 'utf8'), 'local');
  assert.equal(fs.readFileSync(path.join(source, 'z-conflict'), 'utf8'), 'volume');
});

test('document migration rejects symlink traversal', { skip: process.platform === 'win32' }, t => {
  const { source, destination } = temporary(t);
  fs.symlinkSync(destination, path.join(source, 'escape'), 'dir');
  assert.throws(() => mergeDocuments(source, destination), /symbolic/);
});
