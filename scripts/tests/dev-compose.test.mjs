// Docker configuration integration tests; resolves secrets privately and never logs the JSON.
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { test } from 'node:test';
import { modePlan, ROOT } from '../dev.mjs';

for (const local of [[], ['backend'], ['frontend'], ['backend', 'frontend'],
  ['ollama'], ['backend', 'ollama'], ['frontend', 'ollama'], ['backend', 'frontend', 'ollama']]) {
  test(`Compose configuration: ${local.join(',') || 'all Docker'}`, () => {
    const plan = modePlan(local);
    const result = spawnSync('docker', ['compose', ...plan.files.flatMap(f => ['-f', f]),
      'config', '--format', 'json'], { cwd: ROOT, encoding: 'utf8' });
    assert.equal(result.status, 0, 'Compose config must resolve without printing credentials');
    const config = JSON.parse(result.stdout);
    assert.equal(Object.hasOwn(config.services, 'ollama'), !local.includes('ollama'));
    assert.equal(Object.hasOwn(config.services.backend.depends_on, 'ollama'), !local.includes('ollama'));
    for (const name of ['postgres', 'qdrant', 'backend-migrate']) {
      assert.ok(Object.hasOwn(config.services.backend.depends_on, name));
    }
    for (const name of ['agent-worker', 'agent-service']) {
      assert.equal(config.services[name].environment.BACKEND_INTERNAL_URL, 'http://backend:8080');
      for (const secret of ['OPENAI_API_KEY', 'DB_PASSWORD', 'QDRANT_API_KEY']) {
        assert.ok(!Object.hasOwn(config.services[name].environment, secret));
      }
      assert.ok(!Object.hasOwn(config.services[name].networks, 'dev_postgres_host'));
      assert.ok(!Object.hasOwn(config.services[name].environment, 'OLLAMA_BASE_URL'));
      assert.ok(!config.services[name].extra_hosts?.length);
      for (const network of ['ai_net', 'model_egress_net', 'edge_net']) {
        assert.ok(!Object.hasOwn(config.services[name].networks, network));
      }
    }
    if (local.includes('backend')) {
      const backend = config.services.backend;
      assert.deepEqual(Object.keys(backend.environment).sort(),
        ['PM_RELAY_HOST', 'PM_RELAY_PORT', 'PYTHONDONTWRITEBYTECODE']);
      assert.equal(backend.volumes.length, 1);
      assert.ok(!backend.ports?.length);
      for (const network of ['agent_api_net', 'n8n_api_net', 'edge_net']) {
        assert.ok(Object.hasOwn(backend.networks, network));
      }
      assert.equal(backend.read_only, true);
    } else {
      assert.equal(config.services.backend.environment.OLLAMA_BASE_URL,
        local.includes('ollama') ? 'http://host.docker.internal:11434' : 'http://ollama:11434');
      assert.ok(config.services.backend.volumes.some(v =>
        v.target === '/var/lib/peoplemind/documents' && v.type === 'bind'));
    }
    if (local.includes('ollama')) {
      assert.ok(config.services.backend.extra_hosts.includes('host.docker.internal=host-gateway'));
    }
    if (local.length) {
      for (const port of config.services['dev-gateway'].ports) assert.equal(port.host_ip, '127.0.0.1');
      assert.deepEqual(Object.keys(config.services['dev-gateway'].networks), ['edge_net']);
    }
    assert.equal(config.services.n8n.ports[0].host_ip, '127.0.0.1');
  });
}
